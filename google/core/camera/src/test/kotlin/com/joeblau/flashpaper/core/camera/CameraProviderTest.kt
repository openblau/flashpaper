package com.joeblau.flashpaper.core.camera

import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class CameraProviderTest {
    @Test
    fun leavingOnboardingDoesNotCancelCameraStartupForTheNextPreview() = runTest {
        val startup = object : CompletableFuture<Any>(), ListenableFuture<Any> {
            override fun addListener(listener: Runnable, executor: Executor) {
                whenCompleteAsync({ _, _ -> listener.run() }, executor)
            }
        }
        val executor = Executor { it.run() }
        val first = async(start = CoroutineStart.UNDISPATCHED) { startup.awaitSharedProvider(executor) }
        first.cancelAndJoin()
        assertFalse(startup.isCancelled)

        val next = async(start = CoroutineStart.UNDISPATCHED) { startup.awaitSharedProvider(executor) }
        val provider = Any()
        startup.complete(provider)
        assertSame(provider, next.await())
    }
}
