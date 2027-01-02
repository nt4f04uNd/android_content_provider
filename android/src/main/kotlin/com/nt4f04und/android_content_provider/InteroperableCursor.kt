package com.nt4f04und.android_content_provider

import android.content.ContentResolver
import android.database.Cursor
import android.os.Build
import com.nt4f04und.android_content_provider.Registrable.Owner
import io.flutter.plugin.common.BinaryMessenger
import java.lang.Exception
import java.lang.IllegalArgumentException
import java.util.*

class InteroperableCursor(
        private val contentResolver: ContentResolver,
        private val cursor: Cursor,
        messenger: BinaryMessenger,
        id: String = UUID.randomUUID().toString())
    : Utils, Interoperable<Interoperable.InteroperableMethodChannel>(
        messenger,
        id,
        AndroidContentProviderPlugin.TrackingMapKeys.CURSOR.value,
        InteroperableMethodChannel(
                messenger = messenger,
                classId = "${AndroidContentProviderPlugin.channelPrefix}/Cursor",
                id = id,
                codec = AndroidContentProviderPlugin.pluginMethodCodec)) {

    private val methodChannel get() = channel?.channel
    private val observers get() = RegistrableContentObserver.registry(messenger)

    @Synchronized
    override fun destroy() {
        if (channel == null) return
        try {
            cursor.close()
        } finally {
            observers.unregisterAll(Owner.Cursor(id))
            super.destroy()
        }
    }

    init {
        @Suppress("UNCHECKED_CAST")
        methodChannel!!.setMethodCallHandler { call, result ->
            try {
                val args = call.arguments as Map<String, Any?>?
                when (call.method) {
                    "close" -> {
                        destroy()
                        result.success(null)
                    }
                    "move" -> {
                        result.success(cursor.move(getLong(args!!["offset"])!!.toInt()))
                    }
                    "moveToPosition" -> {
                        result.success(cursor.moveToPosition(getLong(args!!["position"])!!.toInt()))
                    }
                    "moveToFirst" -> {
                        result.success(cursor.moveToFirst())
                    }
                    "moveToLast" -> {
                        result.success(cursor.moveToLast())
                    }
                    "moveToNext" -> {
                        result.success(cursor.moveToNext())
                    }
                    "moveToPrevious" -> {
                        result.success(cursor.moveToPrevious())
                    }
                    "registerContentObserver" -> {
                        val observerId = args!!["observer"] as String
                        synchronized(this) {
                            check(channel != null) { "Cursor is closed" }
                            observers.register(observerId, Owner.Cursor(id)) {
                                cursor.registerContentObserver(it.observer)
                            }
                        }
                        result.success(null)
                    }
                    "unregisterContentObserver" -> {
                        val observerId = args!!["observer"] as String
                        synchronized(this) {
                            check(channel != null) { "Cursor is closed" }
                            observers.unregister(observerId, Owner.Cursor(id)) {
                                cursor.unregisterContentObserver(it.observer)
                            }
                        }
                        result.success(null)
                    }
                    "setNotificationUri" -> {
                        cursor.setNotificationUri(contentResolver, getUri(args!!["uri"]))
                        result.success(null)
                    }
                    "setNotificationUris" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            cursor.setNotificationUris(contentResolver, getUris(args!!["uris"])!!)
                            result.success(null)
                        } else {
                            result.success(null)
                        }
                    }
                    "getNotificationUri" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                            result.success(cursor.notificationUri)
                        } else {
                            result.success(null)
                        }
                    }
                    "getNotificationUris" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            result.success(cursor.notificationUris)
                        } else {
                            result.success(null)
                        }
                    }
                    "setExtras" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            cursor.extras = mapToBundle(asMap(args!!["extras"]))
                            result.success(null)
                        } else {
                            result.success(null)
                        }
                    }
                    "getExtras" -> {
                        result.success(cursor.extras)
                    }
                    "respond" -> {
                        result.success(cursor.respond(mapToBundle(asMap(args!!["extras"]))))
                    }
                    "commitGetBatch" -> {
                        synchronized(this) {
                            val operations = args!!["operations"] as ArrayList<ArrayList<Any>>
                            result.success(applyBatch(operations))
                        }
                    }
                    "commitRangeGetBatch" -> {
                        synchronized(this) {
                            val start = getLong(args!!["start"])!!.toInt()
                            val end = getLong(args["end"])!!.toInt()
                            val initialPosition = cursor.position
                            if (initialPosition != start && !cursor.moveToPosition(start)) {
                                // we are out of range and cannot iterate
                                result.success(listOf<Any>())
                            } else {
                                try {
                                    val operations = args["operations"] as ArrayList<ArrayList<Any>>
                                    val results = mutableListOf<List<Any?>>()
                                    for (i in start..end) {
                                        results.add(applyBatch(operations))
                                        if (!cursor.moveToNext()) {
                                            break
                                        }
                                    }
                                    result.success(results)
                                } finally {
                                    cursor.moveToPosition(initialPosition)
                                }
                            }
                        }
                    }
                }
            } catch (e : Exception) {
                methodCallFail(result, e)
            }
        }
    }

    private fun applyBatch(operations : ArrayList<ArrayList<Any>>) : MutableList<Any?> {
        val results = mutableListOf<Any?>()
        for (operationTuple in operations) {
            if (operationTuple.isEmpty() || operationTuple.size > 2) {
                throw IllegalArgumentException(
                        "Invalid operation format: operation had length ${operationTuple.size}, " +
                                "but must have 1 or 2")
            }
            val argument =
                    if (operationTuple.size > 1) operationTuple[1]
                    else null
            val resultValue = when (val operation = operationTuple.first() as String) {
                "getCount" -> cursor.count
                "getPosition" -> cursor.position
                "isFirst" -> cursor.isFirst
                "isLast" -> cursor.isLast
                "isBeforeFirst" -> cursor.isBeforeFirst
                "isAfterLast" -> cursor.isAfterLast
                "getColumnIndex" -> cursor.getColumnIndex(argument as String)
                "getColumnIndexOrThrow" -> cursor.getColumnIndexOrThrow(argument as String)
                "getColumnName" -> cursor.getColumnName(getLong(argument)!!.toInt())
                "getColumnNames" -> cursor.columnNames
                "getColumnCount" -> cursor.columnCount
                "getBytes" -> cursor.getBlob(getLong(argument)!!.toInt())
                "getString" -> cursor.getString(getLong(argument)!!.toInt())
                "getShort" -> cursor.getShort(getLong(argument)!!.toInt())
                "getInt" -> cursor.getInt(getLong(argument)!!.toInt())
                "getLong" -> cursor.getLong(getLong(argument)!!.toInt())
                "getFloat" -> cursor.getFloat(getLong(argument)!!.toInt())
                "getDouble" -> cursor.getDouble(getLong(argument)!!.toInt())
                "getType" -> cursor.getType(getLong(argument)!!.toInt())
                "isNull" -> cursor.isNull(getLong(argument)!!.toInt())
                else -> throw IllegalArgumentException("Unsupported operation: $operation")
            }
            results.add(resultValue)
        }
        return results
    }
}