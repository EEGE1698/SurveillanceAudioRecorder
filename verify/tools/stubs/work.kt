package androidx.work
import android.content.Context
import java.util.concurrent.TimeUnit
class Data { fun getString(key: String): String? = null }
class WorkerParameters { val inputData: Data = Data() }
abstract class ListenableWorker(appContext: Context, workerParams: WorkerParameters) {
    val applicationContext: Context = appContext
    val inputData: Data = workerParams.inputData
    val runAttemptCount: Int = 0
    open class Result {
        companion object {
            fun success(): Result = Result()
            fun failure(): Result = Result()
            fun retry(): Result = Result()
        }
    }
}
abstract class CoroutineWorker(context: Context, params: WorkerParameters) : ListenableWorker(context, params) {
    abstract suspend fun doWork(): Result
}
enum class NetworkType { NOT_REQUIRED, CONNECTED, UNMETERED, NOT_ROAMING, METERED }
enum class BackoffPolicy { EXPONENTIAL, LINEAR }
enum class ExistingWorkPolicy { REPLACE, KEEP, APPEND, APPEND_OR_REPLACE }
class Constraints {
    class Builder {
        fun setRequiredNetworkType(networkType: NetworkType): Builder = this
        fun setRequiresBatteryNotLow(requiresBatteryNotLow: Boolean): Builder = this
        fun setRequiresCharging(b: Boolean): Builder = this
        fun build(): Constraints = Constraints()
    }
}
open class WorkRequest {
    companion object { const val MIN_BACKOFF_MILLIS: Long = 10000L }
}
class OneTimeWorkRequest : WorkRequest() {
    class Builder {
        fun setConstraints(constraints: Constraints): Builder = this
        fun setInputData(inputData: Data): Builder = this
        fun setBackoffCriteria(policy: BackoffPolicy, backoffDelay: Long, timeUnit: TimeUnit): Builder = this
        fun addTag(tag: String): Builder = this
        fun build(): OneTimeWorkRequest = OneTimeWorkRequest()
    }
}
inline fun <reified W : ListenableWorker> OneTimeWorkRequestBuilder(): OneTimeWorkRequest.Builder =
    OneTimeWorkRequest.Builder()
fun workDataOf(vararg pairs: Pair<String, Any?>): Data = Data()
abstract class WorkManager {
    abstract fun enqueueUniqueWork(uniqueWorkName: String, existingWorkPolicy: ExistingWorkPolicy, work: OneTimeWorkRequest)
    abstract fun cancelUniqueWork(uniqueWorkName: String)
    abstract fun cancelAllWorkByTag(tag: String)
    companion object { fun getInstance(context: Context): WorkManager = throw RuntimeException("stub") }
}
