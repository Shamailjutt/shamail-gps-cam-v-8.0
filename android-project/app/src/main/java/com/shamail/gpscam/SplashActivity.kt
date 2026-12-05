package com.shamail.gpscam

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.shamail.gpscam.data.AuthManager
import com.shamail.gpscam.databinding.ActivitySplashBinding

class SplashActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySplashBinding
    private val handler = Handler(Looper.getMainLooper())
    private var navigated = false

    private val routeRunnable = Runnable {
        navigateNext()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val baseTop = binding.root.paddingTop
        val baseBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = baseTop + bars.top, bottom = baseBottom + bars.bottom)
            insets
        }

        binding.splashBrandContainer.apply {
            alpha = 0f
            scaleX = 0.92f
            scaleY = 0.92f
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(480L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }

        handler.postDelayed(routeRunnable, 950L)
    }

    override fun onDestroy() {
        handler.removeCallbacks(routeRunnable)
        super.onDestroy()
    }

    private fun navigateNext() {
        if (navigated || isFinishing || isDestroyed) return
        navigated = true

        val nextIntent = if (AuthManager.isRememberedSessionActive(this)) {
            AuthManager.getCurrentRole(this)
            Intent(this, MainActivity::class.java)
        } else {
            Intent(this, AppLoginActivity::class.java)
        }
        startActivity(nextIntent)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }
}
