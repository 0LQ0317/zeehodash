package com.iris.su7sim

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * SU7 Cluster Sim — 独立 Android 模拟器。
 * 全屏横屏渲染 1280×320（SU7 仪表超宽比例）动画：
 * 翻转开机 → P 档驻车 → P→D 过渡 → 行驶循环。
 * 触控：左侧 28% / 右侧 28% 切换驾驶模式（ECO/COMFORT/SPORT/SPORT+），
 * 中间点击/长按重播开机翻转动画。
 */
class MainActivity : Activity() {

    private lateinit var renderer: Su7Renderer
    private lateinit var simView: SimView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = android.graphics.Color.BLACK
        window.navigationBarColor = android.graphics.Color.BLACK
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }

        renderer = Su7Renderer()
        simView = SimView()
        setContentView(simView)
    }

    override fun onResume() {
        super.onResume()
        renderer.onResume()
        simView.postFrame()
    }

    override fun onPause() {
        super.onPause()
        renderer.onPause()
        simView.stopFrame()
    }

    private inner class SimView : View(this) {
        private val frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                renderer.update(System.currentTimeMillis())
                invalidate()
                if (attached) Choreographer.getInstance().postFrameCallback(this)
            }
        }
        private var attached = false
        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L

        init {
            setBackgroundColor(android.graphics.Color.BLACK)
            isClickable = true
        }

        fun postFrame() {
            if (!attached) {
                attached = true
                Choreographer.getInstance().postFrameCallback(frameCallback)
            }
        }

        fun stopFrame() {
            attached = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            renderer.draw(canvas, width, height)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downAt = System.currentTimeMillis()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val held = System.currentTimeMillis() - downAt
                    val w = width.toFloat()
                    if (held > 650L) {
                        renderer.replay()
                    } else if (downX < w * 0.28f) {
                        renderer.nextMode(-1)
                    } else if (downX > w * 0.72f) {
                        renderer.nextMode(1)
                    } else {
                        renderer.replay()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
