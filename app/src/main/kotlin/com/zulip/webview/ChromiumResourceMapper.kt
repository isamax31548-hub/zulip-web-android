package com.zulip.webview

import android.annotation.SuppressLint
import android.content.Context
import java.lang.reflect.Modifier

/**
 * Remaps mutable static resource ID fields in Chromium's precompiled `gen.base_module.R$*`
 * classes to the actual `0x7f...` IDs compiled by Gradle for this application.
 *
 * Safe no-op when `gen.base_module.R$*` is not on the classpath (e.g. Robolectric JVM tests).
 */
object ChromiumResourceMapper {
    private val RESOURCE_TYPES = listOf(
        "anim",
        "animator",
        "array",
        "attr",
        "bool",
        "color",
        "dimen",
        "drawable",
        "font",
        "fraction",
        "id",
        "integer",
        "interpolator",
        "layout",
        "menu",
        "mipmap",
        "plurals",
        "raw",
        "string",
        "style",
        "styleable",
        "transition",
        "xml",
    )

    private val SOURCE_R_PREFIXES = listOf(
        "com.zulip.webview.R",
        "androidx.appcompat.R",
        "androidx.core.R",
    )

    @Volatile
    private var remapped = false

    @SuppressLint("DiscouragedApi")
    fun remapAll(context: Context) {
        if (remapped) return
        synchronized(this) {
            if (remapped) return
            remapped = true
            try {
                // Quick check: if gen.base_module.R$id is absent (unit tests), skip cleanly.
                Class.forName("gen.base_module.R\$id")
            } catch (_: Throwable) {
                return
            }

            val resources = context.resources
            val pkgName = context.packageName

            for (type in RESOURCE_TYPES) {
                val targetClass = try {
                    Class.forName("gen.base_module.R\$$type")
                } catch (_: Throwable) {
                    continue
                }

                val lookup = HashMap<String, Any>()
                for (prefix in SOURCE_R_PREFIXES) {
                    val srcClass = try {
                        Class.forName("$prefix\$$type")
                    } catch (_: Throwable) {
                        continue
                    }
                    for (field in srcClass.declaredFields) {
                        if (!Modifier.isStatic(field.modifiers)) continue
                        if (lookup.containsKey(field.name)) continue
                        try {
                            field.isAccessible = true
                            val v = field.get(null)
                            if (v != null) {
                                lookup[field.name] = v
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                for (targetField in targetClass.declaredFields) {
                    if (!Modifier.isStatic(targetField.modifiers) || Modifier.isFinal(targetField.modifiers)) {
                        continue
                    }
                    try {
                        targetField.isAccessible = true
                        val mapped = lookup[targetField.name]
                        if (mapped != null) {
                            if (targetField.type == Int::class.javaPrimitiveType && mapped is Int) {
                                targetField.setInt(null, mapped)
                            } else if (targetField.type == IntArray::class.java && mapped is IntArray) {
                                targetField.set(null, mapped)
                            }
                        } else if (targetField.type == Int::class.javaPrimitiveType && type != "styleable") {
                            val dynamicId = resources.getIdentifier(targetField.name, type, pkgName)
                            if (dynamicId != 0) {
                                targetField.setInt(null, dynamicId)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }
}
