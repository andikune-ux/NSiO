package com.example.iomus

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity

class IOMusPlaybackService:Service(){
    override fun onCreate(){super.onCreate();ensureChannel();startForeground(ID,notification("iOMus","Menyiapkan musik"))}
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        val title=intent?.getStringExtra("title").orEmpty().ifBlank{"iOMus"}
        val artist=intent?.getStringExtra("artist").orEmpty().ifBlank{"Musik online"}
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ID,notification(title,artist))
        return START_NOT_STICKY
    }
    private fun notification(title:String,artist:String)=NotificationCompat.Builder(this,CHANNEL)
        .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(title).setContentText(artist)
        .setCategory(NotificationCompat.CATEGORY_TRANSPORT).setOngoing(true).setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setContentIntent(PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()
    private fun ensureChannel(){if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O){val m=getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager;if(m.getNotificationChannel(CHANNEL)==null)m.createNotificationChannel(NotificationChannel(CHANNEL,"iOMus",NotificationManager.IMPORTANCE_LOW).apply{description="Pemutaran musik iOMus di latar belakang";setShowBadge(false)})}}
    override fun onBind(intent:Intent?):IBinder?=null
    companion object{
        private const val CHANNEL="nsio_iomus_playback"
        private const val ID=1002
        fun start(context:Context,track:IOMusTrack){ContextCompat.startForegroundService(context,Intent(context,IOMusPlaybackService::class.java).putExtra("title",track.title).putExtra("artist",track.artist))}
        fun stop(context:Context){context.stopService(Intent(context,IOMusPlaybackService::class.java))}
    }
}
