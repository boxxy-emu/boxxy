package com.boxxy

import android.view.Surface

object NativeInterface {
    // Button masks matching CONTROLLER_BUTTON_* in xemu-input.h
    const val BUTTON_A           = 1 shl 0
    const val BUTTON_B           = 1 shl 1
    const val BUTTON_X           = 1 shl 2
    const val BUTTON_Y           = 1 shl 3
    const val BUTTON_DPAD_LEFT   = 1 shl 4
    const val BUTTON_DPAD_UP     = 1 shl 5
    const val BUTTON_DPAD_RIGHT  = 1 shl 6
    const val BUTTON_DPAD_DOWN   = 1 shl 7
    const val BUTTON_BACK        = 1 shl 8
    const val BUTTON_START       = 1 shl 9
    const val BUTTON_WHITE       = 1 shl 10
    const val BUTTON_BLACK       = 1 shl 11
    const val BUTTON_LSTICK      = 1 shl 12
    const val BUTTON_RSTICK      = 1 shl 13

    // Axis indices matching CONTROLLER_AXIS_* in xemu-input.h
    const val AXIS_LTRIG    = 0
    const val AXIS_RTRIG    = 1
    const val AXIS_LSTICK_X = 2
    const val AXIS_LSTICK_Y = 3
    const val AXIS_RSTICK_X = 4
    const val AXIS_RSTICK_Y = 5

    // Axis range: -32767 to +32767 for sticks, 0 to 32767 for triggers
    const val AXIS_MAX = 32767

    external fun startEmulation(
        surface: Surface,
        configPath: String,
        mcpxPath: String,
        biosPath: String,
        hddPath: String,
        isoPath: String,         // empty string = no disc (boot to dashboard)
        renderer: String,        // "VULKAN", "OPENGL", or "" for default
        hookLibDir: String,      // applicationInfo.nativeLibraryDir (adrenotools hook .so location)
        driverDir: String,       // dir containing custom Vulkan driver .so; "" = system driver
        driverName: String       // soname of custom Vulkan driver; "" = system driver
    )

    external fun stopEmulation()
    external fun pauseEmulation()
    external fun resumeEmulation()

    /**
     * Notify native code of a surface change.
     * Pass null when the surface is destroyed (app background/rotation).
     * Pass the new Surface when it is recreated.
     * Must NOT be called on the first surface creation — use startEmulation() instead.
     */
    external fun setSurface(surface: Surface?)

    /** Press a button (mask = one or more BUTTON_* constants OR'd together). */
    external fun sendButtonDown(mask: Int)
    /** Release a button. */
    external fun sendButtonUp(mask: Int)
    /** Set an axis value. axis = AXIS_* constant, value in [-32767, 32767]. */
    external fun sendAxis(axis: Int, value: Int)
    /** Terminate the emulation process and return to MainActivity. */
    external fun requestExit()
    /** Stop the VM and flush all block devices to disk (clears qcow2 dirty bit). */
    external fun flushBlockDevices()
    /** Returns total rendered frame count; sample twice over a known interval to compute FPS. */
    external fun getRenderedFrameCount(): Int

    /**
     * Returns the worst frame time (ms) seen since the last call, then resets
     * the accumulator. Measures real eglSwapBuffers intervals — call once per
     * second from the overlay runnable.
     */
    external fun getWorstFrameTimeMs(): Int

    /**
     * Slow guest frames (50-399 ms) since the emulator started.  Only ever
     * grows; sample it twice to count the slow frames in between.
     */
    external fun getSlowFrameCount(): Int

    /** Real shader compiles this session (either renderer; cache hits excluded). */
    external fun getCompiledShaderCount(): Int

    /** Milliseconds since the last real shader compile, or -1 if none yet. */
    external fun getMsSinceShaderCompile(): Long

    /**
     * Set the display aspect ratio.
     * 0 = Native (integer scale of 640×480, centered)
     * 1 = Auto   (stretch to fill)
     * 2 = 4:3    (pillarbox/letterbox)
     * 3 = 16:9   (stretch to fill, default)
     */
    external fun setAspectRatio(ratio: Int)

    /** Brightness of the displayed picture, in percent (100 = unchanged):
     *  a gamma curve, so black and white stay put.  Takes effect at once. */
    external fun setBrightness(percent: Int)

    /**
     * Set the blit texture filter.
     * nearest=true → GL_NEAREST (sharp/pixel-art).
     * nearest=false → GL_LINEAR (smooth, default).
     */
    external fun setFilterNearest(nearest: Boolean)

    /**
     * Set the internal NV2A surface render scale (1=native, 2=2×, 3=3×).
     * Applied once on the first frame after QEMU/NV2A is initialized.
     * Takes effect on the current session (pass before or shortly after startEmulation).
     */
    external fun setSurfaceScale(scale: Int)

    /**
     * Restore the x86 TSO store barriers that are elided on this uniprocessor
     * guest. Off by default: eliding them removes about two thirds of the
     * frames that fall below 20 fps. Turn it on only to rule the elision out
     * as the cause of graphical corruption or audio glitching.
     * Invalidates all translated code, so there is a brief hitch.
     */
    external fun setAccurateMemoryOrdering(enabled: Boolean)

    external fun setLdapr(enabled: Boolean)

    /** Skip the Xbox kernel's startup busy-waits; must precede startEmulation. */
    external fun setFastBoot(enabled: Boolean)

    /** Background shader compilation (Vulkan); set before startEmulation(). */
    external fun setAsyncShaders(enabled: Boolean)
    /** Whose shaders to prepare before the console starts, and the installed
     *  build: a new one checks them all again.  Before startEmulation(). */
    external fun setShaderRecipes(game: String, build: String)
    /** -1 once the console has started, else 0..1000 through the shaders. */
    external fun getShaderPrepareProgress(): Int
    /** Start the console now; the rest is prepared behind the game. */
    external fun skipShaderPrepare()
    /** Honour the guest's x87 rounding mode (C4). Before startEmulation(). */
    external fun setX87Rounding(enabled: Boolean)
    /** The Xbox's widescreen setting (EEPROM VideoFlags). Before startEmulation(). */
    external fun setWidescreen(enabled: Boolean)
    /** Change the Xbox's widescreen setting while it runs, as its dashboard
     *  would.  Auto aspect follows at once; games read it when they start. */
    external fun setWidescreenLive(enabled: Boolean)
    /** The running Xbox's widescreen setting (it may have changed it itself,
     *  in the dashboard); Boxxy's setting before the machine exists. */
    external fun isWidescreen(): Boolean

    /** True once the emulated controller's USB devices exist -- a save state
     *  cannot be loaded before then. */
    external fun isInputReady(): Boolean

    /**
     * Save current VM state to a named snapshot inside the qcow2 HDD image.
     * Slot name convention: "slot_1" … "slot_8".
     *
     * Returns null on success, or a human-readable reason it failed.
     *
     * BLOCKS until the QEMU main loop has finished the snapshot — call it from
     * a background thread, never from the UI thread.
     */
    external fun saveState(name: String): String?

    /**
     * Load a previously saved VM snapshot by name.
     *
     * Returns null on success, or a human-readable reason it failed — which
     * includes the case of a slot that does not exist.
     *
     * BLOCKS until the QEMU main loop has finished restoring — call it from a
     * background thread, never from the UI thread.
     */
    external fun loadState(name: String, keepPlace: Boolean = false): String?

    /**
     * Back to where the game was when the last load with keepPlace replaced
     * it, in-game saves included.  The place this leaves is kept in turn, so
     * calling it again goes forward again.  Blocks; returns as [loadState].
     */
    external fun undoLoad(): String?

    /** What [undoLoad] would do: 0 nothing, 1 undo a load, 2 undo the undo. */
    external fun getUndoState(): Int

    /** Forget that place, freeing about 70 MB.  Blocks. */
    external fun dropUndo()

    /** Game companions: guest RAM from [addr] into the direct buffer [out] (its
     *  first [len] bytes).  False outside RAM or before the machine exists. */
    external fun readGuestRam(addr: Long, out: java.nio.ByteBuffer, len: Int): Boolean

    /** Game mods: if [expect] is at guest virtual address [va], write [bytes]
     *  there (or with [checkOnly], only say so).  [current], if given, gets what
     *  was there.  Returns a com.boxxy.mods.PatchResult code.  Blocks up to 2 s:
     *  call off the main thread. */
    external fun patchGuest(va: Long, expect: ByteArray, bytes: ByteArray, checkOnly: Boolean,
                            current: ByteArray?): Int

    /** Game mods: every patch of the game's mods, to put in (or take out, where
     *  [on] is false) as a save state is loaded, before the console runs.  One
     *  element per patch, a mod's together; [original] and [patched] hold all
     *  their bytes end to end. */
    external fun setMods(mod: IntArray, on: BooleanArray, va: LongArray, len: IntArray,
                         original: ByteArray, patched: ByteArray)

    /** Game mods: draw [pixels] wherever the game uses the texture with this
     *  size, format (NV097 colour format) and [hash].  Before emulation starts.
     *  See hw/xbox/nv2a/pgraph/vk/texture-replace.h. */
    external fun addTexture(format: Int, width: Int, height: Int, hash: Long, scale: Int,
                            rects: IntArray, pixels: ByteArray): Boolean

    /** The same, without an image: draw that texture enlarged with sharp edges.  [marks]: it is a meter's. */
    external fun sharpenTexture(format: Int, width: Int, height: Int, hash: Long, marks: Boolean): Boolean

    /** Diagnostics (debuggable builds only): copy of guest physical memory. */
    external fun debugReadPhys(addr: Long, len: Int): ByteArray?

    /**
     * Return the names of all snapshots currently stored in the HDD image.
     * Returns an empty array when no snapshots exist or QEMU is not initialized.
     */
    external fun listStates(): Array<String>

    /**
     * Delete save states replaced by newer saves.  ~80 ms of emulator time
     * each, so call it while the game is paused, off the UI thread.
     */
    external fun pruneStates()

    /** Delete a snapshot by name; null on success, else the reason.  Blocks. */
    external fun deleteState(name: String): String?

    /**
     * Returns the current Xbox rumble motor intensities as [left, right],
     * each in range 0–65535. Poll at ~100 ms intervals during emulation.
     */
    external fun getRumble(): IntArray

    /**
     * Returns up to 60 frame time samples (ms) in chronological order (oldest first).
     * Each value is the eglSwapBuffers interval for one rendered frame.
     * Use for a rolling frame time bar graph.
     */
    external fun getFrameTimeHistory(): IntArray

    /**
     * Returns the time (ms) the render thread spent waiting for the PGRAPH thread
     * to finish compositing the last frame (nv2a_get_framebuffer_surface sync wait).
     * High values indicate GPU rendering is the bottleneck.
     */
    external fun getPgraphSyncWaitMs(): Int

    /**
     * Bracket a frame-profiling measurement window.
     *
     * [starting] = true resets the accumulators; false emits one SUMMARY line to
     * logcat tag `xemu-frameprof` covering exactly that window.
     */
    external fun frameprofMark(starting: Boolean)

    /**
     * Enable HRTF 3D positional audio.  Applies on the next audio frame, so it
     * can be toggled while a game is running.
     */
    external fun setHrtf(enabled: Boolean)

    /**
     * Run the deterministic benchmark: advance exactly [frames] guest frames
     * with no input, then log the wall time and the number of translation
     * blocks executed.  Wall time is the performance metric; the TB count
     * verifies that two runs actually did the same guest work.
     */
    external fun startBenchmark(frames: Int)

    /**
     * Skip the Xbox startup animation.  Read when the machine is created, so
     * this must be set before [startEmulation]; changing it later has no
     * effect until the next launch.
     */
    external fun setSkipBootAnim(enabled: Boolean)

    /**
     * This launch loads a save state right away, so the save library puts no
     * in-game saves back first.  Must precede [startEmulation].
     */
    external fun setResumeLaunch(resume: Boolean)

    /**
     * Networking for the emulated Xbox (NAT), and the upstream DNS server its
     * automatic DNS resolves through (an IPv4 address).  Read when the machine
     * is created: set before [startEmulation].
     */
    external fun setNetwork(enabled: Boolean, dns: String)

    /**
     * Forward this device's 127.0.0.1:[hostPort] to the guest's TCP
     * [guestPort] (0, 0: none).  Loopback only, so nothing else on the
     * network can reach it.  Needs [setNetwork] on; set before [startEmulation].
     */
    external fun setNetForward(hostPort: Int, guestPort: Int)

    /**
     * Send every DNS query the guest makes to the resolver on this device's
     * 127.0.0.1:[port] (0: off, queries go where the guest sends them).
     * Takes effect at once.
     */
    external fun setDnsRedirect(port: Int)

    /**
     * Take the disc out the first time the guest restarts, so quitting a
     * tool disc (Insignia's Setup Assistant) boots the dashboard rather than
     * the disc again.  Set before [startEmulation].
     */
    external fun setEjectOnReset(enabled: Boolean)

    /**
     * Xbox Live as seen on the network: "state\taccount", state one of off,
     * connecting, online, offline, error:<code>.  Cheap; poll it.
     */
    external fun getXboxLiveStatus(): String

    /**
     * Number of voice-processing worker threads (0 = process synchronously on
     * the APU thread).  Read once when the APU starts, so this must be set
     * before [startEmulation]; changing it later has no effect.
     */
    external fun setVoiceWorkers(n: Int)
}
