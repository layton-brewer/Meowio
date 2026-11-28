package com.nuvio.app.features.downloads

import android.app.job.JobParameters
import android.app.job.JobService
import android.net.Network
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@RequiresApi(34)
class DownloadsTransferJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // All maps are keyed by the job's generation and only touched on the main thread.
    private val runs = mutableMapOf<String, Job>()

    /** The network each job should download over now; Android updates it in [onNetworkChanged]. */
    private val networks = mutableMapOf<String, Network?>()

    /** The transfer each job is downloading right now (its own, or one it took from the queue). */
    private val inFlight = mutableMapOf<String, Job>()
    private val currentFile = mutableMapOf<String, String>()

    override fun onStartJob(params: JobParameters): Boolean = startTransfer(params)

    override fun onNetworkChanged(params: JobParameters) {
        val generation = params.extras.getString(AndroidDownloadScheduler.GENERATION) ?: return
        if (runs[generation]?.isActive != true) return
        val network = params.network
        networks[generation] = network
        // Without a network the current connection fails by itself and is retried as usual. With a
        // new one, only the transfer in flight is restarted on it (it resumes from where it was);
        // the job and its place in the queue are kept, so a queued download is not dropped or
        // failed by retries over the network that just went away.
        if (network != null) inFlight[generation]?.cancel()
    }

    private fun startTransfer(params: JobParameters): Boolean {
        val scheduler = DownloadsPlatformDownloader.scheduler(this)
        val fileName = params.extras.getString(AndroidDownloadScheduler.FILE_NAME) ?: return false
        val generation = params.extras.getString(AndroidDownloadScheduler.GENERATION) ?: return false
        val own = scheduler.store.get(fileName)?.takeIf { it.generation == generation && scheduler.isActive(it) }
        // This job's own download may already be done (another job picked it up from the queue);
        // then it carries on with the queue instead.
        val first = own ?: scheduler.claimNextQueued() ?: return false
        DownloadsLiveStatusPlatform.initialize(this)
        showNotification(params, first)
        val run = scope.launch(start = CoroutineStart.LAZY) {
            try {
                var current: AndroidDownloadTransfer? = first
                var retryOwn = false
                while (current != null) {
                    val transfer: AndroidDownloadTransfer = current
                    val isOwn = transfer.generation == generation
                    if (transfer !== first) showNotification(params, transfer)
                    currentFile[generation] = transfer.item.fileName
                    val retry = try {
                        var outcome: Boolean? = null
                        while (outcome == null) {
                            outcome = coroutineScope {
                                val attempt = async {
                                    scheduler.execute(transfer, networks[generation] ?: params.network) { updated ->
                                        updated.item.totalBytes?.let { updateEstimatedNetworkBytes(params, it, 0L) }
                                        updateTransferredNetworkBytes(params, updated.item.downloadedBytes, 0L)
                                        DownloadsLiveStatusPlatform.notifyTransfer(updated.item)
                                    }
                                }
                                inFlight[generation] = attempt
                                try {
                                    attempt.await()
                                } catch (stopped: CancellationException) {
                                    // Only this attempt was cancelled (the network changed): go again
                                    // on the new network. A stopped job cancels this whole loop instead.
                                    if (!currentCoroutineContext().isActive) throw stopped
                                    scheduler.claim(transfer.item.fileName, transfer.item.downloadedBytes)
                                    null
                                } finally {
                                    if (inFlight[generation] === attempt) inFlight.remove(generation)
                                }
                            }
                        }
                        outcome
                    } finally {
                        scheduler.release(transfer.item.fileName)
                    }
                    scheduler.notifyCurrent(transfer.item.fileName)
                    if (retry) {
                        if (isOwn) {
                            // Android retries this job after a short wait; the queue continues then.
                            retryOwn = true
                            break
                        }
                        // A queued download hit a network error: give the connection a moment.
                        delay(QUEUED_RETRY_DELAY_MS)
                    }
                    // Next one from the queue, so the downloads keep going without the app open.
                    current = scheduler.claimNextQueued()
                }
                jobFinished(params, retryOwn)
            } finally {
                if (runs[generation] === currentCoroutineContext()[Job]) {
                    runs.remove(generation)
                    networks.remove(generation)
                    currentFile.remove(generation)
                }
            }
        }
        networks[generation] = params.network
        runs.put(generation, run)?.cancel()
        run.start()
        return true
    }

    private fun showNotification(params: JobParameters, transfer: AndroidDownloadTransfer) {
        setNotification(params, DownloadsLiveStatusPlatform.notificationId(transfer.item.id),
            DownloadsLiveStatusPlatform.buildNotification(this, transfer.item), JOB_END_NOTIFICATION_POLICY_REMOVE)
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val scheduler = DownloadsPlatformDownloader.scheduler(this)
        val fileName = params.extras.getString(AndroidDownloadScheduler.FILE_NAME) ?: return false
        val generation = params.extras.getString(AndroidDownloadScheduler.GENERATION) ?: return false
        val working = currentFile.remove(generation)
        networks.remove(generation)
        inFlight.remove(generation)
        runs.remove(generation)?.cancel()
        if (params.stopReason == JobParameters.STOP_REASON_USER) {
            // The user stopped the download: pause this job's own download and the queued one it was
            // downloading at that moment, so neither starts again by itself. Other queued downloads
            // stay queued.
            scheduler.pause(fileName)
            working?.takeIf { it != fileName }?.let(scheduler::pause)
            return false
        }
        val transfer = scheduler.store.get(fileName)?.takeIf { it.generation == generation }
            ?: return scheduler.hasQueued()
        // Run again later while this download or any queued one still needs downloading.
        return scheduler.isActive(transfer) || scheduler.hasQueued()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val QUEUED_RETRY_DELAY_MS = 15_000L
    }
}
