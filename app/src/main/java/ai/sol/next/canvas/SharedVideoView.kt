// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SharedFrameStream
import ai.sol.next.bg.SharedVideoPlayer
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView

/** The system fits a native-size Surface to the inset. Keep an opaque bitmap
 * until the first successful GPU submission on this exact surface. */
internal class SharedVideoView(
    context: Context,
    private val feed: SharedFrameStream,
    private val allowSoftware: Boolean = false,
    private val onVisible: (Boolean) -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {
    private val main = Handler(Looper.getMainLooper())
    private var active: SharedVideoPlayer? = null
    private var local: SharedFrameStream.LocalStream? = null
    @Volatile internal var nativeStream = false
        private set
    private var disposed = false
    private var visible = false
    @Volatile internal var frameObserver: ((Long) -> Unit)? = null

    init {
        holder.addCallback(this)
        setSecure(true)
        holder.setFixedSize(feed.nativeWidth, feed.nativeHeight)
        if (Build.VERSION.SDK_INT >= 35) requestedFrameRate = feed.targetHz.toFloat()
    }

    private fun show(state: Boolean) {
        if (visible == state) return
        visible = state
        feed.videoVisible(this, state)
        onVisible(state)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        stop()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        if (disposed) return
        if (w != feed.nativeWidth || h != feed.nativeHeight) {
            stop()
            return
        }
        if (local != null || active != null) return
        val surface = holder.surface
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            surface.setFrameRate(feed.targetHz.toFloat(), android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
        lateinit var session: SharedFrameStream.LocalStream
        session = feed.LocalStream(surface, { ready ->
            main.post {
                if (!disposed && local === session) {
                    nativeStream = ready
                    show(ready)
                }
            }
        }, { now -> frameObserver?.invoke(now) }) {
            main.post {
                if (!disposed && local === session && surface.isValid) {
                    stop()
                    // A device can reject an EGL window but accept a decoder surface.
                    // Do not displace another full-resolution video subscriber.
                    if (!feed.hasVideoSubscriber) startDecoder(surface)
                }
            }
        }
        local = session
        session.start()
    }

    private fun startDecoder(surface: android.view.Surface) {
        lateinit var player: SharedVideoPlayer
        player = SharedVideoPlayer(feed, surface, allowSoftware, { pts ->
            if (!disposed && active === player) {
                frameObserver?.invoke(pts)
                show(true)
            }
        }) {
            main.post { if (!disposed && active === player) show(false) }
        }
        active = player
        player.start()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) = stop()

    private fun stop() {
        val previous = local
        local = null
        nativeStream = false
        previous?.close()
        val old = active
        active = null
        show(false)
        old?.close()
    }

    fun dispose() {
        disposed = true
        holder.removeCallback(this)
        frameObserver = null
        stop()
    }
}
