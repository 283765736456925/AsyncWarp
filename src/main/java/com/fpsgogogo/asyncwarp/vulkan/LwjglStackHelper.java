package com.fpsgogogo.asyncwarp.vulkan;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.slf4j.Logger;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.function.Supplier;

/**
 * Workaround for LWJGL 3.3.x {@code VkInstance.<init>} stack overflow on modern GPU drivers.
 * <p>
 * LWJGL 3.3.3 enumerates all Vulkan physical device extensions on the thread-local
 * {@link MemoryStack} inside {@code VkInstance.getAvailableDeviceExtensions}. Each
 * {@code VkExtensionProperties} is 260 bytes, so drivers exposing 252+ extensions (e.g.
 * NVIDIA 581+ / 595+) overflow the default 64 KB stack.
 * <p>
 * Calling {@code Configuration.STACK_SIZE.set(...)} from a mod does NOT work in Minecraft
 * because {@code MemoryStack.DEFAULT_STACK_SIZE} is a {@code private static final int}
 * initialized during early GLFW/GL startup before any mod class loads. Meanwhile, under
 * Java 21 JPMS, {@code org.lwjgl} exports but does not open {@code org.lwjgl.system}, so
 * {@code Field.setAccessible(true)} on {@code MemoryStack.TLS} fails with
 * {@code InaccessibleObjectException}.
 * <p>
 * Using {@link Unsafe#staticFieldBase(Field)} / {@link Unsafe#staticFieldOffset(Field)}
 * reads {@code MemoryStack.TLS} without {@code setAccessible(true)}, allowing us to
 * temporarily swap the current thread's {@link MemoryStack} to a 1 MB stack for the
 * duration of {@code new VkInstance(...)}, then restore the original stack in {@code finally}.
 */
public final class LwjglStackHelper {
    /** 1 MB temporary stack covers ~4,000 VkExtensionProperties (260 B each). */
    public static final int VK_INSTANCE_STACK_BYTES = 1024 * 1024;

    private static volatile ThreadLocal<MemoryStack> cachedTls;
    private static volatile boolean tlsResolved;

    private LwjglStackHelper() {
    }

    /**
     * Constructs a {@link VkInstance} while ensuring the calling thread's
     * {@link MemoryStack} has at least {@link #VK_INSTANCE_STACK_BYTES} capacity.
     */
    public static VkInstance createVkInstance(long handle, VkInstanceCreateInfo ci, Logger log) {
        return runWithMinStack(VK_INSTANCE_STACK_BYTES, () -> new VkInstance(handle, ci), log);
    }

    /**
     * Runs {@code action} with the current thread's {@link MemoryStack} guaranteed to be
     * at least {@code minSizeBytes} bytes, restoring the previous stack afterwards.
     */
    public static <T> T runWithMinStack(int minSizeBytes, Supplier<T> action, Logger log) {
        MemoryStack current = MemoryStack.stackGet();
        if (current.getSize() >= minSizeBytes) {
            return action.get();
        }

        ThreadLocal<MemoryStack> tls = resolveMemoryStackTls(log);
        if (tls == null) {
            if (log != null) {
                log.warn("[AsyncWarp][VK] Unable to enlarge LWJGL MemoryStack (current={} KB); "
                        + "if VkInstance creation fails with OutOfMemoryError: Out of stack space, "
                        + "add JVM arg -Dorg.lwjgl.system.stackSize=512", current.getSize() / 1024);
            }
            return action.get();
        }

        MemoryStack previous = tls.get();
        MemoryStack enlarged = MemoryStack.create(minSizeBytes);
        tls.set(enlarged);
        try {
            return action.get();
        } finally {
            tls.set(previous);
        }
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<MemoryStack> resolveMemoryStackTls(Logger log) {
        if (tlsResolved) {
            return cachedTls;
        }
        synchronized (LwjglStackHelper.class) {
            if (tlsResolved) {
                return cachedTls;
            }
            ThreadLocal<MemoryStack> resolved = null;
            try {
                // Ensure MemoryStack.<clinit> has completed so TLS is initialized.
                MemoryStack.stackGet();
                Field tlsField = MemoryStack.class.getDeclaredField("TLS");
                resolved = readStaticFieldViaUnsafe(tlsField);
                if (resolved == null) {
                    // Fallback for environments with --add-opens org.lwjgl/org.lwjgl.system=...
                    tlsField.setAccessible(true);
                    resolved = (ThreadLocal<MemoryStack>) tlsField.get(null);
                }
            } catch (Throwable t) {
                if (log != null) {
                    log.warn("[AsyncWarp][VK] Failed to resolve MemoryStack.TLS: {}", t.toString());
                }
            }
            cachedTls = resolved;
            tlsResolved = true;
            return resolved;
        }
    }

    @SuppressWarnings({"unchecked", "deprecation"})
    private static ThreadLocal<MemoryStack> readStaticFieldViaUnsafe(Field field) {
        try {
            Field theUnsafeField = Unsafe.class.getDeclaredField("theUnsafe");
            theUnsafeField.setAccessible(true);
            Unsafe unsafe = (Unsafe) theUnsafeField.get(null);
            Object base = unsafe.staticFieldBase(field);
            long offset = unsafe.staticFieldOffset(field);
            Object value = unsafe.getObject(base, offset);
            if (value instanceof ThreadLocal<?> tl) {
                return (ThreadLocal<MemoryStack>) tl;
            }
        } catch (Throwable ignored) {
            // Fall through to standard reflection fallback
        }
        return null;
    }
}
