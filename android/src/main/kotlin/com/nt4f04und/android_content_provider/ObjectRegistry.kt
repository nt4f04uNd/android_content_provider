package com.nt4f04und.android_content_provider

import androidx.annotation.CallSuper
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodCodec
import java.lang.IllegalArgumentException

/**
 * Creates a class that can have a Dart counterpart.
 *
 * May have a [channel], but this is not necessary.
 * To release the object resources call [destroy].
 *
 * Use this class when you have a short living instance,
 * which can be released at the end of the method call from Dart.
 * Example - [InteroperableCancellationSignal].
 *
 * Otherwise use [Registrable].
 */
abstract class Interoperable<T : Interoperable.InteroperableChannel>(
        val messenger: BinaryMessenger,
        val id: String,
        private val trackingId: String,
        protected var channel: T?
) {
    private val tracker = TrackingMapFactory.get(messenger)
            .getMap<String, Interoperable<T>>(trackingId)

    init {
        tracker[id] = this
    }

    /** Releases the object resources. Closes channels by default. */
    @CallSuper
    open fun destroy() {
        tracker.remove(id)
        channel?.let {
            it.destroy()
            channel = null
        }
    }

    /** Abstract channel that represents either [InteroperableMethodChannel] or [InteroperableEventChannel]. */
    abstract class InteroperableChannel(
            private val messenger: BinaryMessenger,
            private val classId: String
    ) {
        abstract fun destroy()

        /**
         * Creates a background queue per [classId] and [messenger].
         *
         * For example, all [InteroperableCancellationSignal] will create and share
         * only one [BinaryMessenger.TaskQueue] per single [FlutterEngine].
         */
        fun makeBackgroundTaskQueue(): BinaryMessenger.TaskQueue {
            if (classId.split("/").size != 2) {
                throw IllegalArgumentException("classId had invalid format. It must have the following format 'authority/Class'")
            }
            val taskQueueMap = TrackingMapFactory.get(messenger)
                    .getMap<String, BinaryMessenger.TaskQueue>(
                            AndroidContentProviderPlugin.TrackingMapKeys.BACKGROUND_TASK_QUEUES.value)
            var taskQueue = taskQueueMap[classId]
            if (taskQueue == null) {
                taskQueue = messenger.makeBackgroundTaskQueue(
                    BinaryMessenger.TaskQueueOptions().setIsSerial(false))
                taskQueueMap[classId] = taskQueue
            }
            return taskQueue!!
        }
    }

    /** Wraps [MethodChannel]. */
    class InteroperableMethodChannel(
            messenger: BinaryMessenger,
            classId: String,
            id: String,
            codec: MethodCodec
    ) : InteroperableChannel(messenger, classId) {
        var channel: MethodChannel? = null

        init {
            channel = MethodChannel(
                    messenger,
                    "$classId/$id",
                    codec,
                    makeBackgroundTaskQueue())
        }

        @CallSuper
        override fun destroy() {
            channel?.let {
                it.setMethodCallHandler(null)
                channel = null
            }
        }
    }

    /** Wraps [EventChannel]. */
    class InteroperableEventChannel(
            messenger: BinaryMessenger,
            classId: String,
            id: String,
            codec: MethodCodec
    ) : InteroperableChannel(messenger, classId) {
        var channel: EventChannel? = null
        var sink: EventChannel.EventSink? = null

        init {
            channel = EventChannel(
                    messenger,
                    "$classId/$id",
                    codec,
                    makeBackgroundTaskQueue())
            channel!!.setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    sink = events
                }

                override fun onCancel(arguments: Any?) {
                    sink?.endOfStream()
                    sink = null
                }
            })
        }

        @CallSuper
        override fun destroy() {
            sink?.let {
                it.endOfStream()
                sink = null
            }
            channel?.let {
                it.setStreamHandler(null)
                channel = null
            }
        }
    }
}

/** An [Interoperable] shared by the cursors and resolver that registered it. */
abstract class Registrable<T : Interoperable.InteroperableChannel>(
        messenger: BinaryMessenger,
        id: String,
        trackingId: String,
        channel: T?
) : Interoperable<T>(messenger, id, trackingId, channel) {
    sealed interface Owner {
        data object Resolver : Owner
        data class Cursor(val id: String) : Owner
    }

    private val owners = mutableSetOf<Owner>()

    override fun destroy() {
        check(owners.isEmpty()) { "Cannot destroy a registered object" }
        super.destroy()
    }

    /**
     * Each ID maps to one object until its last owner unregisters or closes.
     * Owners serialize their own registration and teardown. The shared map protects changes
     * across owners, without holding its lock during calls to Android.
     */
    class Registry<T : Registrable<out InteroperableChannel>>(
            messenger: BinaryMessenger,
            registryId: String,
            private val create: (String) -> T) {
        // Interoperable adds itself to this map on construction and removes itself on destroy.
        private val entries = TrackingMapFactory.get(messenger).getMap<String, T>(registryId)

        operator fun get(id: String): T? = synchronized(entries) { entries[id] }

        fun register(id: String, owner: Owner, onRegister: (T) -> Unit) {
            val entry: T
            val added: Boolean
            synchronized(entries) {
                entry = entries[id] ?: create(id)
                added = entry.owners.add(owner)
            }
            try {
                // A resolver can register multiple URIs but unregisters them all at once.
                onRegister(entry)
            } catch (e: Exception) {
                if (added) unregister(id, owner)
                throw e
            }
        }

        fun unregister(id: String, owner: Owner, onUnregister: (T) -> Unit = {}) {
            val entry = synchronized(entries) {
                entries[id]?.takeIf { owner in it.owners }
            } ?: return
            onUnregister(entry)
            synchronized(entries) {
                entry.owners.remove(owner)
                if (entry.owners.isEmpty()) entry.destroy()
            }
        }

        fun unregisterAll(owner: Owner, onUnregister: (T) -> Unit = {}) {
            for (id in entries.keys) unregister(id, owner, onUnregister)
        }
    }
}
