package com.teama.laserguide

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.teama.laserguide.databinding.ActivityActivationBinding

class ActivationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityActivationBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (SerialSystem.checkStartup(this)) {
            goToMain()
            return
        }

        binding = ActivityActivationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val hwid = SerialSystem.getHwid(this)
        binding.etHwid.setText(hwid)

        binding.btnCopyHwid.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("HWID", hwid))
            Toast.makeText(this, "تم نسخ المعرّف (HWID)", Toast.LENGTH_SHORT).show()
        }

        binding.btnActivate.setOnClickListener {
            val serial = binding.etSerial.text.toString().trim()
            if (serial.isEmpty()) {
                binding.tvStatus.text = "⚠ أدخل السيريال أولاً"
                binding.tvStatus.setTextColor(Color.parseColor("#ff6060"))
                return@setOnClickListener
            }

            if (SerialSystem.verifySerial(this, serial)) {
                SerialSystem.saveSerial(this, serial)
                binding.tvStatus.text = "✓ تم التفعيل بنجاح"
                binding.tvStatus.setTextColor(Color.parseColor("#00cc66"))
                binding.btnActivate.isEnabled = false
                binding.root.postDelayed({ goToMain() }, 700)
            } else {
                binding.tvStatus.text = "✗ السيريال غير صحيح — تأكد إنه مطابق لجهازك"
                binding.tvStatus.setTextColor(Color.parseColor("#ff6060"))
            }
        }
    }

    private fun goToMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
