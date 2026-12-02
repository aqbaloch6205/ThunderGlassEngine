package com.thunder.glass.internal

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

// Only used for the few non-SDK members the engine still touches (View.mGhostView,
// WindowManagerGlobal.mRoots, ScreenCapture internals). Inside framework.jar the
// hidden-API restrictions do not apply to us.

private val missing = Any()

private val fieldCache = object : ClassValue<ConcurrentHashMap<String, Any>>() {
    override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Any> = ConcurrentHashMap()
}

private val methodCache = object : ClassValue<ConcurrentHashMap<String, Any>>() {
    override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Any> = ConcurrentHashMap()
}

internal fun Class<*>.findField(name: String): Field? {
    val cached = fieldCache.get(this).getOrPut(name) { lookupField(name) ?: missing }
    return cached as? Field
}

private fun Class<*>.lookupField(name: String): Field? {
    var current: Class<*>? = this
    while (current != null) {
        try {
            return current.getDeclaredField(name).apply { isAccessible = true }
        } catch (_: NoSuchFieldException) {
            current = current.superclass
        }
    }
    return null
}

internal fun Any?.field(name: String): Any? = try {
    this?.javaClass?.findField(name)?.get(this)
} catch (_: Throwable) {
    null
}

internal fun Any?.call(name: String, vararg args: Any?): Any? {
    val target = this ?: return null
    return try {
        target.javaClass.findCallable(name, args)?.invoke(target, *args)
    } catch (_: Throwable) {
        null
    }
}

internal fun Class<*>?.callStatic(name: String, vararg args: Any?): Any? {
    val type = this ?: return null
    return try {
        type.findCallable(name, args)?.invoke(null, *args)
    } catch (_: Throwable) {
        null
    }
}

internal fun classOrNull(name: String): Class<*>? = try {
    Class.forName(name)
} catch (_: Throwable) {
    null
}

private fun Class<*>.findCallable(name: String, args: Array<out Any?>): Method? {
    val key = if (args.isEmpty()) name else name + args.joinToString(prefix = "(", postfix = ")") { it?.javaClass?.name ?: "null" }
    val cached = methodCache.get(this).getOrPut(key) { lookupMethod(name, args) ?: missing }
    return cached as? Method
}

private fun Class<*>.lookupMethod(name: String, args: Array<out Any?>): Method? {
    var current: Class<*>? = this
    while (current != null) {
        current.declaredMethods.firstOrNull { it.matches(name, args) }?.let { return it.apply { isAccessible = true } }
        current = current.superclass
    }
    return methods.firstOrNull { it.matches(name, args) }?.apply { isAccessible = true }
}

private fun Method.matches(name: String, args: Array<out Any?>): Boolean =
    this.name == name && parameterTypes.size == args.size &&
            parameterTypes.withIndex().all { (index, type) -> type.accepts(args[index]) }

private fun Class<*>.accepts(value: Any?): Boolean {
    if (value == null) return !isPrimitive
    if (isInstance(value)) return true
    return when (name) {
        "boolean" -> value is Boolean
        "int" -> value is Int
        "long" -> value is Long
        "float" -> value is Float
        "double" -> value is Double
        "short" -> value is Short
        "byte" -> value is Byte
        "char" -> value is Char
        else -> false
    }
}
