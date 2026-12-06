package com.example.quickdeploy.console.secure;

import com.example.quickdeploy.wire.ApiEnvelope;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Holds the handler response until it can be sent as authenticated records. */
final class CapturedResponse extends HttpServletResponseWrapper implements AutoCloseable {
    private final Path body;
    private final FileOutputStream file;
    private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final ServletOutputStream stream;
    private PrintWriter writer;
    private int status = 200;
    private String encoding = StandardCharsets.UTF_8.name();
    private Locale locale = Locale.getDefault();
    private long size;
    private boolean exceeded;

    CapturedResponse(HttpServletResponse outer, Path body) throws IOException {
        super(outer);
        this.body = body;
        file = new FileOutputStream(body.toFile());
        stream = new ServletOutputStream() {
            @Override public void write(int value) throws IOException { reserve(1); file.write(value); }
            @Override public void write(byte[] bytes, int off, int length) throws IOException {
                reserve(length);
                file.write(bytes, off, length);
            }
            @Override public void flush() throws IOException { file.flush(); }
            @Override public void close() throws IOException { flush(); }
            @Override public boolean isReady() { return true; }
            @Override public void setWriteListener(WriteListener listener) { throw new IllegalStateException("Async writes are unsupported"); }
        };
    }

    ApiEnvelope.Response envelope() {
        return new ApiEnvelope.Response(status, getContentType(), getHeader("Content-Disposition"));
    }

    boolean exceeded() { return exceeded; }

    boolean hasBody() throws IOException {
        flushBuffer();
        return Files.size(body) > 0;
    }

    @Override public void setStatus(int sc) { status = sc; }
    @Override public int getStatus() { return status; }
    @Override public void sendError(int sc) throws IOException { resetBuffer(); status = sc; }
    @Override public void sendError(int sc, String message) throws IOException { sendError(sc); }
    @Override public void sendRedirect(String location) throws IOException {
        resetBuffer();
        status = SC_FOUND;
        setHeader("Location", location);
    }

    @Override public void setHeader(String name, String value) {
        if (value == null) headers.remove(name);
        else headers.put(name, new ArrayList<>(List.of(value)));
    }
    @Override public void addHeader(String name, String value) {
        if (value != null) headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
    }
    @Override public void setIntHeader(String name, int value) { setHeader(name, Integer.toString(value)); }
    @Override public void addIntHeader(String name, int value) { addHeader(name, Integer.toString(value)); }
    @Override public void setDateHeader(String name, long date) { setHeader(name, Long.toString(date)); }
    @Override public void addDateHeader(String name, long date) { addHeader(name, Long.toString(date)); }
    @Override public boolean containsHeader(String name) { return headers.containsKey(name); }
    @Override public String getHeader(String name) {
        List<String> values = headers.get(name);
        return values == null ? null : values.get(0);
    }
    @Override public Collection<String> getHeaders(String name) { return headers.getOrDefault(name, List.of()); }
    @Override public Collection<String> getHeaderNames() { return headers.keySet(); }
    @Override public void addCookie(Cookie cookie) { throw new IllegalStateException("The console API does not use cookies"); }

    @Override public void setContentType(String type) { setHeader("Content-Type", type); }
    @Override public String getContentType() { return getHeader("Content-Type"); }
    @Override public void setContentLength(int len) { setContentLengthLong(len); }
    @Override public void setContentLengthLong(long len) { setHeader("Content-Length", Long.toString(len)); }
    @Override public void setCharacterEncoding(String charset) { if (writer == null && charset != null) encoding = charset; }
    @Override public String getCharacterEncoding() { return encoding; }
    @Override public void setLocale(Locale locale) { this.locale = locale; }
    @Override public Locale getLocale() { return locale; }

    @Override public ServletOutputStream getOutputStream() { return stream; }
    @Override public PrintWriter getWriter() {
        if (writer == null) writer = new PrintWriter(new OutputStreamWriter(stream, Charset.forName(encoding)));
        return writer;
    }
    @Override public void setBufferSize(int size) { /* The captured response is file-backed. */ }
    @Override public int getBufferSize() { return 0; }
    @Override public boolean isCommitted() { return false; }
    @Override public void flushBuffer() throws IOException {
        if (writer != null) writer.flush();
        file.flush();
    }
    @Override public void resetBuffer() {
        try {
            flushBuffer();
            file.getChannel().truncate(0).position(0);
            size = 0;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot reset captured response", e);
        }
    }
    @Override public void reset() {
        resetBuffer();
        headers.clear();
        status = 200;
        encoding = StandardCharsets.UTF_8.name();
    }

    private void reserve(int bytes) throws IOException {
        size += bytes;
        if (size > ApiEnvelope.MAX_BODY_BYTES) {
            exceeded = true;
            throw new IOException("Response exceeds size limit");
        }
    }

    @Override public void close() throws IOException {
        try { flushBuffer(); } finally { file.close(); }
    }
}
