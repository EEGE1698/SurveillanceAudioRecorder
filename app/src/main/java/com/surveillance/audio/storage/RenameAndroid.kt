package com.surveillance.audio.storage

import android.content.Context
import com.surveillance.audio.callrec.CallMeta
import com.surveillance.audio.upload.AudioUploadWorker
import java.io.File

/** [RenameCoordinator] 在真實環境的接線：帳本、儲存層、通話附註與備份 Worker。 */
class AndroidRenamePorts(context: Context) : RenameCoordinator.Ports {
    private val app = context.applicationContext

    override val stagingDir: File get() = StoreFactory.staging(app).dir
    override fun ledgerEntry(path: String): RecordingLedger.Entry? = RecordingLedger.entry(app, path)
    override fun ledgerRename(oldPath: String, newPath: String) { RecordingLedger.rename(app, oldPath, newPath) }
    override fun renameVisible(entry: RecordingEntry, target: String): RecordingEntry? =
        StoreFactory.create(app).rename(entry, target)
    override fun callMetaRename(oldName: String, newName: String) { CallMeta.rename(app, oldName, newName) }
    override fun cancelBackup(file: File) { AudioUploadWorker.cancel(app, file) }
    override fun enqueueBackup(file: File) { AudioUploadWorker.enqueue(app, file) }
}
