@file:Suppress("unused", "UNUSED_PARAMETER")
package android.content.res

import java.io.FileNotFoundException
import java.io.InputStream

/** 測試用：assets 的內容由測試決定。 */
open class AssetManager {
    open fun open(fileName: String): InputStream = throw FileNotFoundException(fileName)
}
