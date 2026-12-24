@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.sheets

import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * A process that stores the first file for ann, says so, then imports the second for ann and for bob without the last
 * step of `store`, says `CUT`, and waits to be killed.
 */
internal object SheetChatChild {
    @JvmStatic
    fun main(arguments: Array<String>) = runBlocking<Unit> {
        val uploads = Uploads(Path.of(arguments[0]))
        println("DONE " + uploads.store(Caller("ann"), Path.of(arguments[1])).single().rows)
        uploads.import(Caller("ann"), Path.of(arguments[2]))
        uploads.import(Caller("bob"), Path.of(arguments[2]))
        println("CUT")
        Thread.sleep(Long.MAX_VALUE)
    }
}
