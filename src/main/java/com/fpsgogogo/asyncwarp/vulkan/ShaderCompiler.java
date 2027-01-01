package com.fpsgogogo.asyncwarp.vulkan;

import org.lwjgl.system.Configuration;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * Runtime GLSL -> SPIR-V compiler using lwjgl-shaderc, with version-aware disk extraction
 * and hot-reload change detection (config/asyncwarp/shaders/<name>).
 */
public final class ShaderCompiler {
    private static final String RESOURCE_PREFIX = "/assets/asyncwarp/shaders/";
    private static final String BUNDLED_WIN64_SHADERC = "/assets/asyncwarp/natives/windows/x64/shaderc.dll";
    private static volatile boolean nativeConfigured = false;

    private final Path diskShaderDir;
    private final Logger log;

    public ShaderCompiler(Path gameDir, Logger log) {
        this.diskShaderDir = gameDir.resolve("config").resolve("asyncwarp").resolve("shaders");
        this.log = log;
        ensureShadercNativeConfigured(gameDir, log);
    }

    private static synchronized void ensureShadercNativeConfigured(Path gameDir, Logger log) {
        if (nativeConfigured || Configuration.SHADERC_LIBRARY_NAME.get() != null) {
            return;
        }
        String os = System.getProperty("os.name", "");
        String arch = System.getProperty("os.arch", "");
        if (os.length() < 7 || !os.regionMatches(true, 0, "Windows", 0, 7) || !arch.contains("64")) {
            return;
        }
        try (InputStream in = ShaderCompiler.class.getResourceAsStream(BUNDLED_WIN64_SHADERC)) {
            if (in == null) {
                return;
            }
            byte[] bytes = in.readAllBytes();
            String bundledHash = sha256HexBytes(bytes);
            String shortHash = bundledHash.substring(0, Math.min(8, bundledHash.length()));
            Path nativesDir = gameDir.resolve("config").resolve("asyncwarp").resolve("natives");
            Path dllPath = nativesDir.resolve("shaderc-" + shortHash + ".dll");
            Path hashPath = nativesDir.resolve("shaderc-" + shortHash + ".dll.sha256");
            Files.createDirectories(nativesDir);

            boolean needWrite = true;
            if (Files.exists(dllPath) && Files.exists(hashPath)) {
                try {
                    long size = Files.size(dllPath);
                    String existingHash = Files.readString(hashPath, StandardCharsets.UTF_8).trim();
                    if (size == bytes.length && bundledHash.equals(existingHash)) {
                        needWrite = false;
                    }
                } catch (IOException ignored) {
                    needWrite = true;
                }
            }
            if (needWrite) {
                Files.write(dllPath, bytes);
                Files.writeString(hashPath, bundledHash, StandardCharsets.UTF_8);
            }
            String absPath = dllPath.toAbsolutePath().toString();
            Configuration.SHADERC_LIBRARY_NAME.set(absPath);
            nativeConfigured = true;
            log.info("[AsyncWarp][Shader] Configured bundled shaderc native: {}", absPath);
        } catch (IOException e) {
            log.warn("[AsyncWarp][Shader] Failed extracting bundled shaderc native: {}", e.getMessage());
        }
    }

    /**
     * Ensures the shader file exists on disk and stays synchronized with mod upgrades while preserving
     * manual developer edits for live hot-reload.
     */
    public Path ensureDiskShader(String fileName) {
        Path diskPath = diskShaderDir.resolve(fileName);
        Path hashPath = diskShaderDir.resolve("." + fileName + ".bundled_sha256");
        try {
            String bundled = readBundledResource(fileName);
            if (bundled == null) {
                return diskPath;
            }
            String bundledHash = sha256Hex(bundled);
            Files.createDirectories(diskShaderDir);

            boolean shouldWrite = false;
            if (!Files.exists(diskPath)) {
                shouldWrite = true;
            } else if (!Files.exists(hashPath)) {
                // Legacy extracted shader (no sidecar hash) -> refresh to bundled version
                shouldWrite = true;
            } else {
                String lastBundledHash = Files.readString(hashPath, StandardCharsets.UTF_8).trim();
                if (!bundledHash.equals(lastBundledHash)) {
                    String diskContent = Files.readString(diskPath, StandardCharsets.UTF_8);
                    String diskHash = sha256Hex(diskContent);
                    // Only overwrite if user did not customize the previous bundled file
                    if (diskHash.equals(lastBundledHash)) {
                        shouldWrite = true;
                    } else {
                        log.info("[AsyncWarp][Shader] Keeping user-modified disk shader {} (bundled version updated).", fileName);
                        Files.writeString(hashPath, bundledHash, StandardCharsets.UTF_8);
                    }
                }
            }

            if (shouldWrite) {
                Files.writeString(diskPath, bundled, StandardCharsets.UTF_8);
                Files.writeString(hashPath, bundledHash, StandardCharsets.UTF_8);
                log.info("[AsyncWarp][Shader] Extracted shader {} to {}", fileName, diskPath);
            }
        } catch (IOException e) {
            log.warn("[AsyncWarp][Shader] Could not sync {} to disk: {}", fileName, e.getMessage());
        }
        return diskPath;
    }

    public long getLastModifiedMillis(Path path) {
        try {
            return path != null && Files.exists(path) ? Files.getLastModifiedTime(path).toMillis() : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    public String loadShaderSource(String fileName) {
        Path diskPath = ensureDiskShader(fileName);
        try {
            if (Files.exists(diskPath)) {
                return Files.readString(diskPath, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            log.warn("[AsyncWarp][Shader] Failed reading disk shader {}, falling back to classpath: {}",
                    diskPath, e.getMessage());
        }
        String bundled = readBundledResource(fileName);
        if (bundled == null) {
            throw new IllegalStateException("Missing bundled shader resource: " + RESOURCE_PREFIX + fileName);
        }
        return bundled;
    }

    /**
     * Compiles a GLSL compute shader to SPIR-V. Caller MUST free the returned ByteBuffer with MemoryUtil.memFree().
     */
    public ByteBuffer compileCompute(String fileName, String glslSource) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        if (compiler == 0L || options == 0L) {
            if (options != 0L) Shaderc.shaderc_compile_options_release(options);
            if (compiler != 0L) Shaderc.shaderc_compiler_release(compiler);
            throw new IllegalStateException("Failed to initialize shaderc compiler");
        }
        try {
            // Target Vulkan 1.2 (SPIR-V 1.5) instead of 1.3 (SPIR-V 1.6) to avoid a spirv-opt bug
            // in LWJGL 3.3.1's bundled shaderc ("Unhandled inst type (opcode: 331)").
            Shaderc.shaderc_compile_options_set_target_env(
                    options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_optimization_level(
                    options, Shaderc.shaderc_optimization_level_performance);

            long result = Shaderc.shaderc_compile_into_spv(
                    compiler, glslSource, Shaderc.shaderc_compute_shader, fileName, "main", options);
            try {
                int status = Shaderc.shaderc_result_get_compilation_status(result);
                if (status != Shaderc.shaderc_compilation_status_success) {
                    String err = Shaderc.shaderc_result_get_error_message(result);
                    log.error("[AsyncWarp][Shader] Compilation failed for {}:\n{}", fileName, err);
                    return null;
                }
                ByteBuffer src = Shaderc.shaderc_result_get_bytes(result);
                if (src == null || src.remaining() == 0) {
                    log.error("[AsyncWarp][Shader] Empty SPIR-V output for {}", fileName);
                    return null;
                }
                ByteBuffer copy = MemoryUtil.memAlloc(src.remaining());
                copy.put(src);
                copy.flip();
                log.info("[AsyncWarp][Shader] Compiled {} -> {} bytes SPIR-V", fileName, copy.remaining());
                return copy;
            } finally {
                Shaderc.shaderc_result_release(result);
            }
        } finally {
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    private String readBundledResource(String fileName) {
        try (InputStream in = ShaderCompiler.class.getResourceAsStream(RESOURCE_PREFIX + fileName)) {
            if (in == null) return null;
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("[AsyncWarp][Shader] Failed reading bundled resource {}", fileName, e);
            return null;
        }
    }

    private static String sha256Hex(String text) {
        return sha256HexBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256HexBytes(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(data);
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }
}
