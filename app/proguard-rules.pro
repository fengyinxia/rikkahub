# OAuth registers its Ktor routes directly. Config-based module loading and
# development hot reload use kotlin-reflect, excluded from the app runtime.
-dontwarn kotlin.reflect.full.KCallables
-dontwarn kotlin.reflect.full.KClasses
-dontwarn kotlin.reflect.jvm.ReflectJvmMapping
