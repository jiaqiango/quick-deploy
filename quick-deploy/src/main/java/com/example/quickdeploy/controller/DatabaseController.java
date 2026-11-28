package com.example.quickdeploy.controller;

import com.example.quickdeploy.common.ApiResponse;
import com.example.quickdeploy.model.DatabaseConnectionView;
import com.example.quickdeploy.model.DatabaseQueryResult;
import com.example.quickdeploy.model.DatabaseTable;
import com.example.quickdeploy.model.dto.DatabaseConnectionRequest;
import com.example.quickdeploy.model.dto.DatabaseQueryRequest;
import com.example.quickdeploy.service.DatabaseService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/databases")
public class DatabaseController {
    private final DatabaseService service;

    public DatabaseController(DatabaseService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<List<DatabaseConnectionView>> list() {
        return ApiResponse.ok(service.list());
    }

    @PostMapping
    public ApiResponse<DatabaseConnectionView> save(@Valid @RequestBody DatabaseConnectionRequest request) {
        return ApiResponse.ok("数据库连接已保存", service.save(request));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        service.delete(id);
        return ApiResponse.ok("数据库连接已删除", null);
    }

    @PostMapping("/test")
    public ApiResponse<DatabaseService.ConnectionTestResult> test(@Valid @RequestBody DatabaseConnectionRequest request) {
        return ApiResponse.ok(service.test(request));
    }

    @GetMapping("/{id}/tables")
    public ApiResponse<List<DatabaseTable>> tables(@PathVariable String id) {
        return ApiResponse.ok(service.tables(id));
    }

    @PostMapping("/{id}/query")
    public ApiResponse<DatabaseQueryResult> query(@PathVariable String id, @Valid @RequestBody DatabaseQueryRequest request) {
        return ApiResponse.ok(service.query(id, request));
    }
}
