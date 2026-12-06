package com.example.quickdeploy.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLSequenceExpr;
import com.alibaba.druid.sql.ast.expr.SQLVariantRefExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertInto;
import com.alibaba.druid.sql.ast.statement.SQLMergeStatement;
import com.alibaba.druid.sql.ast.statement.SQLReplaceStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlSelectQueryBlock;
import com.alibaba.druid.sql.dialect.mysql.visitor.MySqlASTVisitor;
import com.alibaba.druid.sql.dialect.oracle.ast.stmt.OracleMultiInsertStatement;
import com.alibaba.druid.sql.dialect.oracle.visitor.OracleASTVisitor;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGSelectQueryBlock;
import com.alibaba.druid.sql.dialect.postgresql.visitor.PGASTVisitor;
import com.alibaba.druid.sql.parser.ParserException;
import com.alibaba.druid.sql.parser.SQLParserFeature;
import com.alibaba.druid.sql.parser.SQLParserUtils;
import com.alibaba.druid.sql.parser.Token;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.DatabaseType;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Validates one query or data modification using the connection's SQL dialect. */
final class DatabaseSqlValidator {
    private static final Set<String> UNSAFE_FUNCTIONS = Set.of(
            "SLEEP", "BENCHMARK", "PG_SLEEP", "PG_READ_FILE", "PG_READ_BINARY_FILE", "PG_WRITE_FILE",
            "LO_IMPORT", "LO_EXPORT", "DBLINK", "DBLINK_EXEC", "PG_TERMINATE_BACKEND", "PG_CANCEL_BACKEND",
            "SETVAL", "SET_CONFIG", "GET_LOCK", "RELEASE_LOCK");
    private static final Pattern PARSER_LOCATION = Pattern.compile("line (\\d+),? column (\\d+)");

    private DatabaseSqlValidator() {}

    record ValidatedSql(String text, boolean modifiesData) {}

    static ValidatedSql validate(String sql, DatabaseType type) {
        if (sql == null || sql.isBlank() || sql.length() > 50000 || sql.indexOf('\0') >= 0 || sql.indexOf('\u001a') >= 0) {
            throw new BusinessException(400, "SQL 不能为空、包含控制终止符或超过 50000 字符");
        }
        DbType dialect = type == DatabaseType.ORACLE ? DbType.oracle : type == DatabaseType.MYSQL ? DbType.mysql : DbType.postgresql;
        try {
            SqlText text = checkTokens(sql, dialect);
            var parser = SQLParserUtils.createSQLStatementParser(text.validationSql(), dialect, SQLParserFeature.KeepComments);
            parser.config(SQLParserFeature.PrintSQLWhileParsingFailed, false);
            var statements = parser.parseStatementList();
            if (parser.getLexer().token() != Token.EOF || statements.size() != 1) {
                reject("每次只能执行一条 SQL 语句");
            }
            SQLStatement statement = statements.get(0);
            boolean modifiesData = isDataModification(statement);
            if (!modifiesData && !(statement instanceof SQLSelectStatement)) {
                reject("仅支持 SELECT 查询及 INSERT、UPDATE、DELETE、MERGE 等数据修改语句");
            }
            statement.accept(new StatementVisitor(dialect, modifiesData));
            // Preserve dialect syntax, literals and hints; remove only the JDBC delimiter.
            return new ValidatedSql(text.terminator() >= 0 ? sql.substring(0, text.terminator()) : sql, modifiesData);
        } catch (ParserException exception) {
            var location = PARSER_LOCATION.matcher(exception.getMessage() == null ? "" : exception.getMessage());
            String suffix = location.find() ? "（行 " + location.group(1) + "，列 " + location.group(2) + "）" : "";
            throw new BusinessException(400, "SQL 语法解析失败，请检查所选数据库类型和语句语法" + suffix);
        } catch (StackOverflowError exception) {
            throw new BusinessException(400, "SQL 嵌套层级过深，请拆分查询");
        }
    }

    /** Locate the JDBC delimiter without mistaking dialect-specific literals or comments for SQL. */
    private record SqlText(int terminator, String validationSql) {}

    private static SqlText checkTokens(String sql, DbType dialect) {
        char[] validationSql = sql.toCharArray();
        int terminator = -1;
        int depth = 0;
        for (int i = 0; i < sql.length();) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-'
                    && (dialect != DbType.mysql || i + 2 == sql.length() || " \t\r\n\f".indexOf(sql.charAt(i + 2)) >= 0)) {
                i = lineEnd(sql, i + 2);
                continue;
            }
            if (c == '#' && dialect == DbType.mysql) {
                i = lineEnd(sql, i + 1);
                continue;
            }
            if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                if (dialect == DbType.mysql && (sql.startsWith("/*!", i) || sql.startsWith("/*M!", i) || sql.startsWith("/*m!", i))) {
                    reject("不支持 MySQL 执行型注释");
                }
                i = blockCommentEnd(sql, i, dialect == DbType.postgresql);
                continue;
            }
            if (terminator >= 0) reject("每次只能执行一条 SQL 语句");
            if (c == ';') { terminator = i++; continue; }
            if (dialect == DbType.oracle && (i == 0 || !identifierPart(sql.charAt(i - 1)))) {
                int quote = (c == 'q' || c == 'Q') ? i + 1
                        : ((c == 'n' || c == 'N') && i + 1 < sql.length() && (sql.charAt(i + 1) == 'q' || sql.charAt(i + 1) == 'Q')) ? i + 2 : -1;
                if (quote >= 0 && quote + 1 < sql.length() && sql.charAt(quote) == '\'') {
                    char opening = sql.charAt(quote + 1);
                    char closing = switch (opening) { case '[' -> ']'; case '(' -> ')'; case '{' -> '}'; case '<' -> '>'; default -> opening; };
                    if (Character.isWhitespace(opening) || opening == '\'') reject("Oracle 替代引号分隔符不正确");
                    int end = sql.indexOf("" + closing + '\'', quote + 2);
                    if (end < 0) reject("Oracle 替代引号未闭合");
                    maskLiteral(validationSql, i, end + 2);
                    i = end + 2;
                    continue;
                }
            }
            if (dialect == DbType.postgresql && c == '$' && (i == 0 || !identifierPart(sql.charAt(i - 1)))) {
                int end = sql.indexOf('$', i + 1);
                if (end >= 0) {
                    String tag = sql.substring(i, end + 1);
                    if (tag.equals("$$") || tag.matches("\\$[a-zA-Z_][a-zA-Z0-9_]*\\$")) {
                        int closing = sql.indexOf(tag, end + 1);
                        if (closing < 0) reject("PostgreSQL 美元引号未闭合");
                        maskLiteral(validationSql, i, closing + tag.length());
                        i = closing + tag.length();
                        continue;
                    }
                }
            }
            if (c == '\'' || c == '"' || c == '`') {
                boolean pgEscape = dialect == DbType.postgresql && c == '\'' && i > 0
                        && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e')
                        && (i < 2 || !identifierPart(sql.charAt(i - 2)));
                int end = quoteEnd(sql, i, pgEscape, dialect);
                if (pgEscape) maskLiteral(validationSql, i - 1, end);
                else if (dialect == DbType.postgresql && c == '\'' && sql.substring(i, end).indexOf('\\') >= 0) maskLiteral(validationSql, i, end);
                i = end;
                continue;
            }
            if (c == '(' && ++depth > 128) reject("SQL 嵌套层级不能超过 128 层");
            if (c == ')') depth--;
            i++;
        }
        if (depth != 0) reject("SQL 括号未匹配");
        return new SqlText(terminator, new String(validationSql));
    }

    /** Literal bodies carry no SQL structure. Adapt them for parsing only; execute the original text. */
    private static void maskLiteral(char[] sql, int start, int end) {
        for (int i = start; i < end; i++) {
            if (sql[i] != '\n' && sql[i] != '\r') sql[i] = ' ';
        }
        sql[start] = '\'';
        sql[end - 1] = '\'';
    }

    private static int quoteEnd(String sql, int start, boolean pgEscape, DbType dialect) {
        char quote = sql.charAt(start);
        for (int i = start + 1; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\\' && dialect == DbType.mysql) {
                reject("MySQL 反斜杠转义依赖服务端 SQL_MODE，请使用成对引号或 CHAR() 表达");
            }
            if (c == '\\' && pgEscape) { i++; continue; }
            if (c == quote) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) { i++; continue; }
                return i + 1;
            }
        }
        reject("SQL 字符串或标识符引号未闭合");
        return -1;
    }

    private static int lineEnd(String sql, int start) {
        int end = start;
        while (end < sql.length() && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') end++;
        return end;
    }

    private static int blockCommentEnd(String sql, int start, boolean nestedAllowed) {
        int nesting = 1;
        for (int i = start + 2; i + 1 < sql.length(); i++) {
            if (sql.startsWith("/*", i)) {
                if (!nestedAllowed) reject("当前数据库不支持嵌套块注释");
                if (++nesting > 128) reject("SQL 注释嵌套层级过深");
                i++;
            } else if (sql.startsWith("*/", i)) {
                if (--nesting == 0) return i + 2;
                i++;
            }
        }
        reject("SQL 块注释未闭合");
        return -1;
    }

    private static boolean identifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#';
    }

    private static boolean isDataModification(SQLStatement statement) {
        return statement instanceof SQLInsertInto || statement instanceof SQLUpdateStatement
                || statement instanceof SQLDeleteStatement || statement instanceof SQLMergeStatement
                || statement instanceof SQLReplaceStatement || statement instanceof OracleMultiInsertStatement;
    }

    private static final class StatementVisitor extends SQLASTVisitorAdapter implements OracleASTVisitor, PGASTVisitor, MySqlASTVisitor {
        private final DbType dialect;
        private final boolean modifiesData;

        private StatementVisitor(DbType dialect, boolean modifiesData) {
            this.dialect = dialect;
            this.modifiesData = modifiesData;
        }

        @Override
        public void preVisit(SQLObject object) {
            if (object instanceof SQLStatement statement && !(statement instanceof SQLSelectStatement)
                    && !(modifiesData && isDataModification(statement))) {
                reject(modifiesData ? "修改语句的子句仅支持查询和数据修改" : "查询的子句仅支持 SELECT");
            }
            if (object instanceof SQLSelectQueryBlock block) {
                if (block.getInto() != null) reject("不支持 SELECT INTO 写表或导出文件");
                if (!modifiesData && (block.isForUpdate() || block.isForShare()
                        || block instanceof PGSelectQueryBlock pg && pg.getForClause() != null)) {
                    reject("只读查询不能获取行锁");
                }
            }
            if (object instanceof MySqlSelectQueryBlock block) {
                if (block.getProcedureName() != null) reject("不支持在 SELECT 中执行存储过程");
                if (!modifiesData && block.isLockInShareMode()) reject("只读查询不能获取行锁");
            }
            if (object instanceof SQLBinaryOpExpr expression && expression.getOperator() == SQLBinaryOperator.Assignment) {
                reject("不支持给会话变量赋值");
            }
            if (object instanceof SQLVariantRefExpr) reject("不支持会话变量或未绑定的 SQL 参数，请填写参数值");
            if (!modifiesData && object instanceof SQLSequenceExpr sequence && sequence.getFunction() == SQLSequenceExpr.Function.NextVal) {
                reject("只读查询不能递增序列");
            }
            if (object instanceof SQLMethodInvokeExpr method) {
                String name = SQLUtils.normalize(method.getMethodName(), dialect).toUpperCase(Locale.ROOT);
                if (UNSAFE_FUNCTIONS.contains(name) || (!modifiesData && "NEXTVAL".equals(name))) {
                    reject("不支持具有副作用或长时间等待的函数");
                }
            }
        }
    }

    private static void reject(String message) {
        throw new BusinessException(400, message);
    }
}
