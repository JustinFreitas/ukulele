package dev.arbjerg.ukulele.config

import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * Elevates the JVM process priority to Windows `ABOVE_NORMAL_PRIORITY_CLASS` (`0x00008000`) at startup.
 *
 * PM2 on Windows inherits `BelowNormal` (`BasePriority 6`) from Windows Task Scheduler (`Priority = 7`)
 * and passes it to child processes. Setting priority in-process via Win32 `SetPriorityClass` keeps PM2's
 * direct child PID intact without breaking `autorestart` or graceful shutdown.
 */
object WindowsProcessPriority {
    private val log = LoggerFactory.getLogger(WindowsProcessPriority::class.java)
    const val ABOVE_NORMAL_PRIORITY_CLASS: Int = 0x00008000

    private val isWindows: Boolean
        get() = System.getProperty("os.name")?.startsWith("Windows", ignoreCase = true) == true

    private val kernel32: SymbolLookup? by lazy {
        if (!isWindows) return@lazy null
        SymbolLookup.libraryLookup("kernel32", Arena.global())
    }

    private val linker: Linker by lazy { Linker.nativeLinker() }

    private val getCurrentProcessHandle: MethodHandle? by lazy {
        kernel32?.find("GetCurrentProcess")?.orElse(null)?.let { addr ->
            linker.downcallHandle(addr, FunctionDescriptor.of(ValueLayout.ADDRESS))
        }
    }

    private val getPriorityClassHandle: MethodHandle? by lazy {
        kernel32?.find("GetPriorityClass")?.orElse(null)?.let { addr ->
            linker.downcallHandle(addr, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
        }
    }

    private val setPriorityClassHandle: MethodHandle? by lazy {
        kernel32?.find("SetPriorityClass")?.orElse(null)?.let { addr ->
            linker.downcallHandle(
                addr,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
            )
        }
    }

    /**
     * Sets the current Windows process priority class to `ABOVE_NORMAL_PRIORITY_CLASS`.
     * Returns `true` if Windows priority was successfully set (or already `AboveNormal`), `false` on
     * non-Windows platforms or if the Win32 call failed.
     */
    fun elevateToAboveNormal(): Boolean {
        if (!isWindows) return false
        return try {
            val getProc = getCurrentProcessHandle ?: return false
            val setPrio = setPriorityClassHandle ?: return false
            val processHandle = getProc.invokeExact() as MemorySegment
            val ok = (setPrio.invokeExact(processHandle, ABOVE_NORMAL_PRIORITY_CLASS) as Int) != 0
            if (ok) {
                log.info("Set Windows process priority class to AboveNormal (0x{})", Integer.toHexString(ABOVE_NORMAL_PRIORITY_CLASS))
            } else {
                log.warn("Win32 SetPriorityClass(ABOVE_NORMAL_PRIORITY_CLASS) returned false")
            }
            ok
        } catch (t: Throwable) {
            log.warn("Failed to elevate Windows process priority to AboveNormal", t)
            false
        }
    }

    /** Returns the current Win32 process priority class bitmask, or `null` on non-Windows platforms. */
    fun currentPriorityClass(): Int? {
        if (!isWindows) return null
        return try {
            val getProc = getCurrentProcessHandle ?: return null
            val getPrio = getPriorityClassHandle ?: return null
            val processHandle = getProc.invokeExact() as MemorySegment
            val prio = getPrio.invokeExact(processHandle) as Int
            prio.takeIf { it != 0 }
        } catch (t: Throwable) {
            log.warn("Failed to read Windows process priority class", t)
            null
        }
    }
}
