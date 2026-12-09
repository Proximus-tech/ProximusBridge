package com.proximusbridge

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class BridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val serviceChannel = NotificationChannel(
                CHANNEL_BRIDGE,
                "ProximusBridge — Локальный сервер",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Показывает статус локального моста обмена файлами"
            }
            val alertChannel = NotificationChannel(
                CHANNEL_INCOMING,
                "Входящие файлы и текст",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Уведомления о полученных файлах и сообщениях"
            }
            nm.createNotificationChannel(serviceChannel)
            nm.createNotificationChannel(alertChannel)
        }
    }

    companion object {
        const val CHANNEL_BRIDGE = "proximus_bridge_service"
        const val CHANNEL_INCOMING = "proximus_bridge_incoming"
    }
}
