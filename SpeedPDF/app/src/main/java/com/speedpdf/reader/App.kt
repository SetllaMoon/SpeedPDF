package com.speedpdf.reader

import android.app.Application
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Loads the font/CMap resources PDFBox needs. Must run before any PDDocument.
        PDFBoxResourceLoader.init(applicationContext)
    }
}
