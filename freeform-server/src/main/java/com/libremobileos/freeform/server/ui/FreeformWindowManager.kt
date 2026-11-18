/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.server.ui

import android.app.PendingIntent
import android.content.Context
import android.content.IIntentSender
import android.content.pm.ActivityInfo
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.util.DisplayMetrics
import android.util.Slog
import android.view.Display
import com.libremobileos.freeform.ILMOFreeformDesktopListener
import com.libremobileos.freeform.LMOFreeformDesktopWindow
import com.libremobileos.freeform.server.Debug.dlog

object FreeformWindowManager {
    private const val TAG = "FreeformWindowManager"

    private val freeformWindows = HashMap<String, FreeformWindow>(1)
    // Bottom to top, as they are stacked on screen.
    private val windowOrder = ArrayList<FreeformWindow>()
    // The front window of each desktop display, by host display id.
    private val topWindows = HashMap<Int, FreeformWindow>()
    private val desktopListeners = RemoteCallbackList<ILMOFreeformDesktopListener>()
    private var displayListenerRegistered = false
    // Windows whose host display vanished, waiting for a desktop display to come back.
    private val parkedWindows = ArrayList<FreeformWindow>()
    // Long enough to cover a flaky cable and answering the mirror/desktop prompt.
    private const val PARK_TIMEOUT_MS = 60_000L
    private val parkTimeout = Runnable { unparkToDefaultDisplay() }
    // Rebuilt on the system handler, read from binder threads.
    @Volatile private var desktopSnapshot = emptyArray<LMOFreeformDesktopWindow>()
    private var hiddenForRecents = false

    @JvmStatic
    @Synchronized
    fun addWindow(
        handler: Handler, context: Context,
        packageName: String, activityName: String, userId: Int, taskId: Int,
        pendingIntent: PendingIntent?, width: Int, height: Int, densityDpi: Int,
    ) {
        val appConfig = AppConfig(packageName, activityName, pendingIntent, userId, taskId)
        val freeformConfig = FreeformConfig(width, height, densityDpi)
        addWindow(FreeformWindow(handler, context, appConfig, freeformConfig))
    }

    /**
     * Called in system handler
     */
    @JvmStatic
    @Synchronized
    fun addDesktopWindow(
        handler: Handler, context: Context, target: IIntentSender,
        aInfo: ActivityInfo, userId: Int, hostDisplayId: Int, phoneTaskId: Int,
    ) {
        registerDisplayListener(handler, context)
        val freeformId = "${aInfo.packageName},${aInfo.name},$userId"
        val existing = freeformWindows[freeformId]
        if (existing != null && existing.hostDisplayId == hostDisplayId) {
            dlog(TAG, "addDesktopWindow: reusing $freeformId")
            existing.relaunch(target)
            return
        }
        val appConfig = AppConfig(aInfo.packageName, aInfo.name, null, userId,
            phoneTaskId, target, hostDisplayId)
        // Real size and density are taken from the host display in FreeformWindow.
        val freeformConfig = FreeformConfig(0, 0, DisplayMetrics.DENSITY_DEFAULT)
        addWindow(FreeformWindow(handler, context, appConfig, freeformConfig))
    }

    private fun addWindow(window: FreeformWindow) {
        dlog(TAG, "addWindow: freeformId=${window.getFreeformId()}" +
                ", existing freeformWindows=$freeformWindows")
        freeformWindows[window.getFreeformId()]?.let { oldWindow ->
            oldWindow.close()
            oldWindow.destroy("addWindow", false)
        }
        freeformWindows[window.getFreeformId()] = window
        topWindows[window.hostDisplayId] = window
        windowOrder.add(window)
        updateActiveWindow()
    }

    /**
     * Called in system handler
     */
    @JvmStatic
    @Synchronized
    fun raiseWindow(window: FreeformWindow) {
        if (!window.isDesktop) return
        window.raise()
    }

    @JvmStatic
    @Synchronized
    fun onWindowMinimized(window: FreeformWindow) {
        if (topWindows[window.hostDisplayId] === window) topWindows.remove(window.hostDisplayId)
        notifyDesktopChanged()
    }

    @JvmStatic
    @Synchronized
    fun onWindowRestored(window: FreeformWindow) {
        topWindows[window.hostDisplayId] = window
        notifyDesktopChanged()
    }

    /**
     * Called in system handler
     */
    @JvmStatic
    @Synchronized
    fun toggleDesktopWindow(taskId: Int) {
        val window = freeformWindows.values.firstOrNull { it.isDesktop && it.taskId == taskId }
            ?: return
        if (!window.minimized && topWindows[window.hostDisplayId] === window) {
            window.minimize()
        } else {
            raiseWindow(window)
        }
    }

    @JvmStatic
    fun getDesktopWindows(): Array<LMOFreeformDesktopWindow> = desktopSnapshot

    @JvmStatic
    fun registerDesktopListener(listener: ILMOFreeformDesktopListener) {
        desktopListeners.register(listener)
    }

    @JvmStatic
    fun unregisterDesktopListener(listener: ILMOFreeformDesktopListener) {
        desktopListeners.unregister(listener)
    }

    /**
     * Called in system handler
     */
    @JvmStatic
    @Synchronized
    fun notifyDesktopChanged() {
        val snapshot = freeformWindows.values
            // Until the task and display are known there is nothing a launcher could act on.
            .filter { it.isDesktop && it.taskId != -1 && it.displayId >= 0 }
            .map { window ->
                LMOFreeformDesktopWindow().apply {
                    taskId = window.taskId
                    displayId = window.displayId
                    hostDisplayId = window.hostDisplayId
                    minimized = window.minimized
                    packageName = window.packageName
                    userId = window.userId
                }
            }
            .sortedBy { it.taskId }
            .toTypedArray()
        if (snapshot.contentEquals(desktopSnapshot)) return
        desktopSnapshot = snapshot
        val count = desktopListeners.beginBroadcast()
        for (i in 0 until count) {
            try {
                desktopListeners.getBroadcastItem(i).onDesktopWindowsChanged()
            } catch (ignored: RemoteException) {
            }
        }
        desktopListeners.finishBroadcast()
    }

    @JvmStatic
    @Synchronized
    fun countWindowsOn(hostDisplayId: Int): Int =
        freeformWindows.values.count { it.hostDisplayId == hostDisplayId }

    /** Hides all windows while recents is shown, as they would cover it otherwise. */
    @JvmStatic
    @Synchronized
    fun setHiddenForRecents(hidden: Boolean) {
        if (hiddenForRecents == hidden) return
        hiddenForRecents = hidden
        windowOrder.forEach { it.setHiddenForRecents(hidden) }
    }

    @JvmStatic
    @Synchronized
    fun isHiddenForRecents(): Boolean = hiddenForRecents

    /**
     * Records [window] as the top one.
     *
     * @return whether it was below another window
     */
    @JvmStatic
    @Synchronized
    fun moveToTop(window: FreeformWindow): Boolean {
        if (window.isDesktop) topWindows[window.hostDisplayId] = window
        val index = windowOrder.indexOf(window)
        if (index < 0 || index == windowOrder.lastIndex) return false
        windowOrder.removeAt(index)
        windowOrder.add(window)
        updateActiveWindow()
        return true
    }

    private fun updateActiveWindow() {
        windowOrder.forEachIndexed { i, window -> window.setActive(i == windowOrder.lastIndex) }
    }

    /**
     * @param freeformId packageName,activityName,userId
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    fun removeWindow(freeformId: String, close: Boolean = false) {
        val removedWindow = freeformWindows.remove(freeformId) ?: return
        if (topWindows[removedWindow.hostDisplayId] === removedWindow) {
            topWindows.remove(removedWindow.hostDisplayId)
        }
        if (windowOrder.remove(removedWindow)) updateActiveWindow()
        if (close) removedWindow.close()
        if (removedWindow.isDesktop) notifyDesktopChanged()
    }

    /** Drops the mapping only if it still belongs to [window], not a replacement. */
    @JvmStatic
    @Synchronized
    fun removeWindow(window: FreeformWindow) {
        if (freeformWindows[window.getFreeformId()] === window) removeWindow(window.getFreeformId())
        parkedWindows.remove(window)
    }

    private fun registerDisplayListener(handler: Handler, context: Context) {
        if (displayListenerRegistered) return
        displayListenerRegistered = true
        context.getSystemService(DisplayManager::class.java).registerDisplayListener(
            object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {
                    rehostParked(handler, context, displayId)
                }

                override fun onDisplayChanged(displayId: Int) {
                    rehostParked(handler, context, displayId)
                }

                override fun onDisplayRemoved(displayId: Int) = onHostRemoved(handler, displayId)
            }, handler)
    }

    /**
     * Moving tasks recreates their activities, which some apps don't survive, so a brief
     * dropout only parks them.
     * Called in system handler
     */
    @Synchronized
    private fun onHostRemoved(handler: Handler, displayId: Int) {
        freeformWindows.values.filter { it.hostDisplayId == displayId && !it.parked }.forEach {
            Slog.i(TAG, "host display $displayId removed, parking ${it.getFreeformId()}")
            it.park()
            parkedWindows.add(it)
        }
        topWindows.remove(displayId)
        if (parkedWindows.isNotEmpty()) {
            handler.removeCallbacks(parkTimeout)
            handler.postDelayed(parkTimeout, PARK_TIMEOUT_MS)
        }
    }

    /**
     * Called in system handler
     */
    @Synchronized
    private fun rehostParked(handler: Handler, context: Context, displayId: Int) {
        if (parkedWindows.isEmpty()) return
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
        // Only a desktop can take them back; a mirroring display hosts no tasks.
        if (display == null || display.type != Display.TYPE_EXTERNAL || !display.canHostTasks()) {
            return
        }
        handler.removeCallbacks(parkTimeout)
        for (old in ArrayList(parkedWindows)) {
            parkedWindows.remove(old)
            val taskId = old.taskId
            if (taskId == -1) {
                old.destroy("rehost: no task")
                continue
            }
            Slog.i(TAG, "rehosting ${old.getFreeformId()} on display $displayId")
            // The old window lets go once its task moves into the replacement's display.
            if (freeformWindows[old.getFreeformId()] === old) freeformWindows.remove(old.getFreeformId())
            windowOrder.remove(old)
            val appConfig = AppConfig(old.packageName, old.activityName, null,
                old.userId, taskId, null, displayId)
            // Same size keeps the app from being recreated for a configuration change.
            val freeformConfig = FreeformConfig(old.freeformConfig.width,
                old.freeformConfig.height, DisplayMetrics.DENSITY_DEFAULT)
            addWindow(FreeformWindow(handler, context, appConfig, freeformConfig))
        }
    }

    @Synchronized
    private fun unparkToDefaultDisplay() {
        for (window in parkedWindows) {
            Slog.i(TAG, "no desktop came back, moving ${window.getFreeformId()} to default")
            window.moveToDefaultDisplay()
        }
        parkedWindows.clear()
    }
}
