package com.example.quickdeploy.model.dto;

import com.example.quickdeploy.common.BusinessException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** The logical API retains the UTF-8 Base64 SQL field inside the encrypted envelope. */
public record DatabaseQueryRequest(
        @NotBlank(message = "SQL 必须以 UTF-8 Base64 通过 sqlBase64 字段传输")
        @Size(max = 200000, message = "SQL 传输内容超过上限") String sqlBase64,
        @Min(1) @Max(1000) Integer maxRows
) {
    /** 50000 UTF-16 chars encode to at most 150000 UTF-8 bytes, i.e. 200000 Base64 chars. */
    public static DatabaseQueryRequest ofSql(String sql, Integer maxRows) {
        return new DatabaseQueryRequest(sql == null ? null
                : Base64.getEncoder().encodeToString(sql.getBytes(StandardCharsets.UTF_8)), maxRows);
    }

    public String decodeSql() {
        if (sqlBase64 == null || sqlBase64.isBlank()) {
            throw new BusinessException(400, "SQL 必须以 UTF-8 Base64 通过 sqlBase64 字段传输");
        }
        try {
            return new String(Base64.getDecoder().decode(sqlBase64), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "SQL 传输编码无效，请使用 UTF-8 Base64");
        }
    }

    @Override
    public String toString() {
        return "DatabaseQueryRequest[maxRows=" + maxRows + "]";
    }
}
