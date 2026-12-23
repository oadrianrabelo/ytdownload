package com.adrianrabelo.ytdlp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Serviço em primeiro plano que existe enquanto houver download.
 *
 * Sem ele, ao sair do app (ex.: voltar ao YouTube para procurar outro vídeo) o Android
 * congela o processo e o download do yt-dlp falha. Com ele, aparece a notificação
 * "Baixando…" e o processo segue rodando, inclusive com a tela apagada.
 */
class DownloadService : Service() {

    companion object {
        private const val CANAL = "downloads"
        private const val NOTIFICACAO = 4021
        private const val EXTRA_ATIVOS = "ativos"

        /** Espera antes de desligar: a fila costuma começar o próximo item logo em seguida. */
        private const val ESPERA_PARA_DESLIGAR_MS = 15_000L

        @Volatile
        private var rodando = false
        private val principal = Handler(Looper.getMainLooper())
        private var desligar: Runnable? = null

        /** Liga, atualiza ou desliga o serviço conforme o número de downloads ativos. */
        fun atualizar(contexto: Context, ativos: Int) {
            val app = contexto.applicationContext
            principal.post {
                desligar?.let { principal.removeCallbacks(it) }
                desligar = null
                if (ativos > 0) {
                    if (rodando) {
                        // Já está em primeiro plano: só atualiza o texto (religar em segundo
                        // plano seria recusado pelo Android 12+).
                        gerenciador(app).notify(NOTIFICACAO, notificacao(app, ativos))
                    } else {
                        try {
                            ContextCompat.startForegroundService(
                                app,
                                Intent(app, DownloadService::class.java).putExtra(EXTRA_ATIVOS, ativos)
                            )
                        } catch (e: Exception) {
                            // Recusado (app em segundo plano): mostra ao menos a notificação.
                            gerenciador(app).notify(NOTIFICACAO, notificacao(app, ativos))
                        }
                    }
                } else {
                    desligar = Runnable {
                        app.stopService(Intent(app, DownloadService::class.java))
                        gerenciador(app).cancel(NOTIFICACAO)
                    }.also { principal.postDelayed(it, ESPERA_PARA_DESLIGAR_MS) }
                }
            }
        }

        private fun gerenciador(contexto: Context) =
            contexto.getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        private fun notificacao(contexto: Context, ativos: Int): Notification {
            val gerenciador = gerenciador(contexto)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                gerenciador.getNotificationChannel(CANAL) == null
            ) {
                gerenciador.createNotificationChannel(
                    NotificationChannel(CANAL, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Mostra quando há downloads em andamento"
                        setShowBadge(false)
                    }
                )
            }
            val abrir = contexto.packageManager.getLaunchIntentForPackage(contexto.packageName)?.let {
                PendingIntent.getActivity(
                    contexto, 0, it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val texto = if (ativos == 1) "Baixando 1 item…" else "Baixando $ativos itens…"
            return NotificationCompat.Builder(contexto, CANAL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("YTDownload")
                .setContentText("$texto Pode sair do app, o download continua.")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentIntent(abrir)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }
    }

    private var travaCpu: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ativos = intent?.getIntExtra(EXTRA_ATIVOS, 1) ?: 1
        val n = notificacao(this, ativos)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICACAO, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICACAO, n)
        }
        rodando = true
        if (travaCpu == null) {
            // Mantém o processador ativo com a tela apagada; o limite evita bateria presa.
            travaCpu = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YTDownload:download")
                .apply { acquire(3 * 60 * 60 * 1000L) }
        }
        return START_NOT_STICKY
    }

    /** Android 15+: o sistema limita esse tipo de serviço; ao esgotar, encerra direito. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        rodando = false
        travaCpu?.takeIf { it.isHeld }?.release()
        travaCpu = null
        super.onDestroy()
    }
}
