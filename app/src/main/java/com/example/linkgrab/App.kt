package com.example.linkgrab

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        TorrentManager.init(this)
        DownloadRepository.init(this)
        PrivateStore.init(this)
        DownloadedStore.init(this)
    }
}
