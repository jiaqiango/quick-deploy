package com.example.quickdeploy.repository;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.WorkspaceProperties;
import com.example.quickdeploy.model.DatabaseConnectionConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

@Repository
public class DatabaseConnectionRepository {
    private final Path configFile;
    private final ObjectMapper mapper;

    public DatabaseConnectionRepository(WorkspaceProperties properties, ObjectMapper mapper) {
        configFile = Path.of(properties.getWorkspaceRoot()).toAbsolutePath().normalize()
                .resolve(".database-connections/connections.json");
        this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        try {
            Files.createDirectories(configFile.getParent());
            restrictPermissions(configFile.getParent(), "rwx------");
        } catch (IOException e) {
            throw new IllegalStateException("无法初始化数据库连接配置目录", e);
        }
    }

    public synchronized List<DatabaseConnectionConfig> list() {
        if (!Files.exists(configFile)) return List.of();
        try {
            List<DatabaseConnectionConfig> configs = mapper.readValue(configFile.toFile(), new TypeReference<>() {});
            return configs.stream().sorted(Comparator.comparing(DatabaseConnectionConfig::connectionId)).toList();
        } catch (IOException e) {
            throw new BusinessException(500, "读取数据库连接配置失败", e);
        }
    }

    public synchronized Optional<DatabaseConnectionConfig> find(String id) {
        return list().stream().filter(c -> c.connectionId().equals(id)).findFirst();
    }

    public synchronized void save(DatabaseConnectionConfig config) {
        List<DatabaseConnectionConfig> configs = new ArrayList<>(list());
        configs.removeIf(c -> c.connectionId().equals(config.connectionId()));
        configs.add(config);
        write(configs);
    }

    public synchronized void delete(String id) {
        List<DatabaseConnectionConfig> configs = new ArrayList<>(list());
        if (!configs.removeIf(c -> c.connectionId().equals(id))) {
            throw new BusinessException(404, "数据库连接不存在: " + id);
        }
        write(configs);
    }

    private void write(List<DatabaseConnectionConfig> configs) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(configFile.getParent(), "connections-", ".tmp");
            restrictPermissions(temporary, "rw-------");
            mapper.writeValue(temporary.toFile(), configs);
            try {
                Files.move(temporary, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, configFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new BusinessException(500, "保存数据库连接配置失败", e);
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            }
        }
    }

    private void restrictPermissions(Path path, String permissions) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        }
    }
}
