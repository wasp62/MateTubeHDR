package com.matetube.hdr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

object LogViewerDialog {

    fun show(context: Context) {
        val report = AppLogger.buildFullReport(context)
        val savedPath = AppLogger.getSavedExternalLogPath(context)

        val textView = TextView(context).apply {
            text = report
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEAEAEA.toInt())
            setBackgroundColor(0xFF101010.toInt())
            setPadding(24, 20, 24, 20)
            setTextIsSelectable(true)
        }

        val scrollView = ScrollView(context).apply {
            addView(textView)
            post { fullScroll(ScrollView.FOCUS_DOWN) }
        }

        AlertDialog.Builder(context)
            .setTitle("MateTube Teşhis Logu")
            .setView(scrollView)
            .setPositiveButton("Panoya Kopyala") { _, _ ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val safeText = if (report.length > 60000) report.takeLast(60000) else report
                cm.setPrimaryClip(ClipData.newPlainText("MateTube HDR Log", safeText))
                Toast.makeText(
                    context,
                    "Log kopyalandı! Sohbete yapıştırabilirsin.\nDosya: $savedPath",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNeutralButton("Paylaş") { _, _ ->
                val safeText = if (report.length > 45000) report.takeLast(45000) else report
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "MateTube HDR Diagnostic Log")
                    putExtra(Intent.EXTRA_TEXT, safeText)
                }
                context.startActivity(Intent.createChooser(shareIntent, "Logu Paylaş"))
            }
            .setNegativeButton("Temizle") { _, _ ->
                AppLogger.clearAll(context)
                Toast.makeText(context, "Log kayıtları temizlendi.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}
