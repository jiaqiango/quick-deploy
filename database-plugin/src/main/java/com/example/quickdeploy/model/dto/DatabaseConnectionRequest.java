package com.example.quickdeploy.model.dto;

import com.example.quickdeploy.model.DatabaseType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record DatabaseConnectionRequest(
        @NotBlank @Pattern(regexp = "[a-zA-Z0-9_-]{2,64}", message = "连接 ID 必须为 2–64 位字母、数字、下划线或连字符") String connectionId,
        @NotBlank @Size(max = 100) String name,
        @NotNull DatabaseType type,
        @NotBlank @Pattern(regexp = "[a-zA-Z0-9._:-]{1,253}", message = "请输入有效的主机名或 IP 地址") String host,
        @Min(1) @Max(65535) Integer port,
        @NotBlank @Size(max = 128) String database,
        @NotBlank @Size(max = 128) String username,
        @Size(max = 4096) String password
) {
    @Override
    public String toString() {
        return "DatabaseConnectionRequest[connectionId=" + connectionId + ", type=" + type + "]";
    }
}
