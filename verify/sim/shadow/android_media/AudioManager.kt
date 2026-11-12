package android.media

open class AudioManager {
    @Volatile @JvmField var modeValue: Int = 0
    open fun getMode(): Int = modeValue
}
