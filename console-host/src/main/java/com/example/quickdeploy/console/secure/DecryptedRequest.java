package com.example.quickdeploy.console.secure;

import com.example.quickdeploy.wire.ApiEnvelope;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.Part;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

final class DecryptedRequest extends HttpServletRequestWrapper implements AutoCloseable {
    private static final String FILE_CONTENT_TYPE = "multipart/form-data; boundary=quick-deploy-internal";
    private final ApiEnvelope.Request envelope;
    private final URI target;
    private final Path body;
    private final long length;
    private final Part filePart;
    private final Map<String, String[]> parameters;
    private final List<InputStream> bodyStreams = new ArrayList<>();
    private ServletInputStream stream;

    DecryptedRequest(HttpServletRequest outer, ApiEnvelope.Request envelope, URI target, Path body) throws IOException {
        super(outer);
        this.envelope = envelope;
        this.target = target;
        this.body = body;
        length = Files.size(body);
        filePart = envelope.fileName() == null ? null : new UploadPart();
        parameters = queryParameters(target.getRawQuery());
    }

    @Override public String getMethod() { return envelope.method(); }
    @Override public String getRequestURI() { return getContextPath() + target.getRawPath(); }
    @Override public String getServletPath() { return target.getPath(); }
    @Override public String getQueryString() { return target.getRawQuery(); }
    @Override public String getContentType() { return filePart == null ? envelope.contentType() : FILE_CONTENT_TYPE; }
    @Override public String getCharacterEncoding() { return StandardCharsets.UTF_8.name(); }
    @Override public int getContentLength() { return Math.toIntExact(length); }
    @Override public long getContentLengthLong() { return length; }

    @Override public StringBuffer getRequestURL() {
        StringBuffer url = super.getRequestURL();
        int start = url.length() - super.getRequestURI().length();
        return url.replace(start, url.length(), getRequestURI());
    }

    @Override public Map<String, String[]> getParameterMap() { return parameters; }
    @Override public Enumeration<String> getParameterNames() { return Collections.enumeration(parameters.keySet()); }
    @Override public String[] getParameterValues(String name) { return parameters.get(name); }
    @Override public String getParameter(String name) {
        String[] values = getParameterValues(name);
        return values == null ? null : values[0];
    }

    @Override public String getHeader(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "x-deploy-token" -> envelope.apiToken();
            case "x-plugin-admin-token" -> envelope.adminToken();
            case "content-type" -> getContentType();
            case "content-length" -> Long.toString(length);
            case "transfer-encoding", "content-encoding" -> null;
            default -> super.getHeader(name);
        };
    }

    @Override public Enumeration<String> getHeaders(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "x-deploy-token", "x-plugin-admin-token", "content-type", "content-length", "transfer-encoding", "content-encoding" ->
                    getHeader(name) == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(getHeader(name)));
            default -> super.getHeaders(name);
        };
    }

    @Override public Enumeration<String> getHeaderNames() {
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(Collections.list(super.getHeaderNames()));
        names.addAll(List.of("X-Deploy-Token", "X-Plugin-Admin-Token", "Content-Type", "Content-Length"));
        names.removeIf(name -> getHeader(name) == null);
        return Collections.enumeration(names);
    }

    @Override public ServletInputStream getInputStream() throws IOException {
        if (stream == null) {
            InputStream file = openBody();
            stream = new ServletInputStream() {
                @Override public int read() throws IOException { return file.read(); }
                @Override public int read(byte[] data, int off, int len) throws IOException { return file.read(data, off, len); }
                @Override public boolean isFinished() {
                    try { return file.available() == 0; }
                    catch (IOException e) { return true; }
                }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new IllegalStateException("Async reads are unsupported"); }
                @Override public void close() throws IOException { file.close(); }
            };
        }
        return stream;
    }

    @Override public BufferedReader getReader() throws IOException {
        return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    @Override public Collection<Part> getParts() { return filePart == null ? List.of() : List.of(filePart); }
    @Override public Part getPart(String name) { return "file".equals(name) ? filePart : null; }

    @Override public void close() throws IOException {
        IOException failure = null;
        for (InputStream input : bodyStreams) {
            try {
                input.close();
            } catch (IOException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }

    private InputStream openBody() throws IOException {
        InputStream input = Files.newInputStream(body);
        bodyStreams.add(input);
        return input;
    }

    private static Map<String, String[]> queryParameters(String query) {
        if (query == null || query.isEmpty()) return Map.of();
        Map<String, List<String>> collected = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            String[] parts = pair.split("=", 2);
            String name = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            collected.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        Map<String, String[]> result = new LinkedHashMap<>();
        collected.forEach((name, values) -> result.put(name, values.toArray(String[]::new)));
        return Collections.unmodifiableMap(result);
    }

    private final class UploadPart implements Part {
        @Override public InputStream getInputStream() throws IOException { return openBody(); }
        @Override public String getContentType() { return "application/octet-stream"; }
        @Override public String getName() { return "file"; }
        @Override public String getSubmittedFileName() { return envelope.fileName(); }
        @Override public long getSize() { return length; }
        @Override public void write(String targetFile) throws IOException {
            Files.copy(body, Path.of(targetFile), StandardCopyOption.REPLACE_EXISTING);
        }
        @Override public void delete() { /* The exchange owns the verified body file. */ }
        @Override public String getHeader(String name) {
            if (HttpHeaders.CONTENT_DISPOSITION.equalsIgnoreCase(name)) {
                return ContentDisposition.formData().name(getName()).filename(getSubmittedFileName(), StandardCharsets.UTF_8)
                        .build().toString();
            }
            return HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name) ? getContentType() : null;
        }
        @Override public Collection<String> getHeaders(String name) {
            String value = getHeader(name);
            return value == null ? List.of() : List.of(value);
        }
        @Override public Collection<String> getHeaderNames() {
            return List.of(HttpHeaders.CONTENT_DISPOSITION, HttpHeaders.CONTENT_TYPE);
        }
    }
}
