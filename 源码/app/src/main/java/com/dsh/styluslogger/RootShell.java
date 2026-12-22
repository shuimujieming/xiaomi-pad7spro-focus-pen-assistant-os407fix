package com.dsh.styluslogger;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Minimal root-shell runner used only by the on-device fix control screen. */
final class RootShell {
    static final class Result {
        final int exitCode;
        final String output;

        Result(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private RootShell() {}

    static Result run(String command) {
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            try {
                process.getOutputStream().close();
            } catch (Throwable ignored) {
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream in = process.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    bytes.write(buf, 0, n);
                    if (bytes.size() > 128 * 1024) break;
                }
            }
            int code = process.waitFor();
            return new Result(code, new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new Result(-1, t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
