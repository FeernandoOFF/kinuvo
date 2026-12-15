package kinuvo.protocol.operation

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.serializerOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kinuvo.protocol.KnownEnumSet
import kinuvo.protocol.ProtocolJson
import kotlin.reflect.KClass
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.descriptors.nonNullOriginal
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.SerializersModuleCollector

/** Where a value's type appears: a primitive, a named [TypeDefinition], or a list, map or nullable of one. */
@Serializable
sealed interface TypeShape {
    @Serializable @SerialName("string") data object Text : TypeShape
    @Serializable @SerialName("boolean") data object Flag : TypeShape
    @Serializable @SerialName("integer") data object Integer : TypeShape
    @Serializable @SerialName("number") data object Decimal : TypeShape
    /** Any JSON, or a type only known at runtime. */
    @Serializable @SerialName("json") data object Json : TypeShape
    @Serializable @SerialName("ref") data class Ref(val name: String) : TypeShape
    /** With [dropsUnknown], readers drop elements they don't know instead of failing. */
    @Serializable @SerialName("list") data class ListOf(val element: TypeShape, val dropsUnknown: Boolean = false) : TypeShape
    @Serializable @SerialName("map") data class MapOf(val key: TypeShape, val value: TypeShape) : TypeShape
    @Serializable @SerialName("nullable") data class Nullable(val of: TypeShape) : TypeShape
}

/** A named type a [TypeShape.Ref] points to. */
@Serializable
sealed interface TypeDefinition {
    @Serializable @SerialName("object") data class Object(val fields: List<Field> = emptyList()) : TypeDefinition
    @Serializable @SerialName("enum") data class Enumeration(val values: List<String>) : TypeDefinition
    /** One of [variants], told apart by the message's class discriminator; with [fallback], a reader keeps variants it doesn't know. */
    @Serializable @SerialName("union") data class Union(val variants: List<Variant>, val fallback: Boolean = false) : TypeDefinition
}

/** A union case: the discriminator value on the wire, and its shape. */
@Serializable
data class Variant(val tag: String, val shape: TypeShape)

@Serializable
data class Field(val name: String, val shape: TypeShape, val optional: Boolean = false)

/**
 * A payload's type as data: its [root] and every named type it reaches, so recursive types stay finite. A definition is keyed
 * by its serial name, with `#2`, `#3`… for other instantiations of a generic type. Plugins without Kotlin serializers supply it directly.
 */
@Serializable
data class PayloadDescriptor(val root: TypeShape, val definitions: Map<String, TypeDefinition> = emptyMap())

/** The payload of this descriptor; [module] tells which unions have an unknown-variant fallback. */
fun SerialDescriptor.toPayload(module: SerializersModule = ProtocolJson.serializersModule): PayloadDescriptor {
    val definitions = Definitions(module)
    return PayloadDescriptor(shapeOf(this, definitions), definitions.byKey)
}

/** Many payloads' shapes over one set of definitions, as a schema bundle needs. */
class PayloadSet(module: SerializersModule = ProtocolJson.serializersModule) {
    private val definitions = Definitions(module)
    val definitionsByKey: Map<String, TypeDefinition> get() = definitions.byKey

    fun shape(descriptor: SerialDescriptor): TypeShape = shapeOf(descriptor, definitions)
}

/** Named types by descriptor equality, which tells `Box<String>` from `Box<Int>` although both are serialized as `Box`. */
@OptIn(ExperimentalSerializationApi::class)
private class Definitions(val module: SerializersModule) {
    val byKey = LinkedHashMap<String, TypeDefinition>()
    private val keys = HashMap<SerialDescriptor, String>()

    fun key(descriptor: SerialDescriptor): String? = keys[descriptor]

    fun claim(descriptor: SerialDescriptor): String {
        val name = descriptor.serialName
        val key = generateSequence(1) { it + 1 }.map { if (it == 1) name else "$name#$it" }.first { it !in byKey }
        keys[descriptor] = key
        byKey[key] = TypeDefinition.Object()
        return key
    }

    private val fallbacks: Set<String> by lazy { fallbacksOf(module) }

    fun hasFallback(sealed: SerialDescriptor) = sealed.serialName in fallbacks
}

/** Serial names of the base types [module] gives a default deserializer, which reads variants this build doesn't know. */
@OptIn(ExperimentalSerializationApi::class, InternalSerializationApi::class)
private fun fallbacksOf(module: SerializersModule): Set<String> = buildSet {
    module.dumpTo(object : SerializersModuleCollector {
        override fun <T : Any> contextual(kClass: KClass<T>, provider: (List<KSerializer<*>>) -> KSerializer<*>) {}
        override fun <Base : Any, Sub : Base> polymorphic(baseClass: KClass<Base>, actualClass: KClass<Sub>, actualSerializer: KSerializer<Sub>) {}
        override fun <Base : Any> polymorphicDefaultSerializer(baseClass: KClass<Base>, defaultSerializerProvider: (Base) -> SerializationStrategy<Base>?) {}
        override fun <Base : Any> polymorphicDefaultDeserializer(baseClass: KClass<Base>, defaultDeserializerProvider: (String?) -> DeserializationStrategy<Base>?) {
            baseClass.serializerOrNull()?.let { add(it.descriptor.serialName) }
        }
    })
}

@OptIn(ExperimentalSerializationApi::class)
private fun shapeOf(nullable: SerialDescriptor, definitions: Definitions): TypeShape {
    val descriptor = if (nullable.isNullable) nullable.nonNullOriginal else nullable
    val name = descriptor.serialName
    val shape = when {
        name.startsWith("kotlinx.serialization.json.") -> TypeShape.Json
        descriptor.isInline -> shapeOf(descriptor.getElementDescriptor(0), definitions)
        else -> when (val kind = descriptor.kind) {
            PrimitiveKind.BOOLEAN -> TypeShape.Flag
            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> TypeShape.Integer
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> TypeShape.Decimal
            PrimitiveKind.CHAR, PrimitiveKind.STRING -> TypeShape.Text
            StructureKind.LIST -> TypeShape.ListOf(shapeOf(descriptor.getElementDescriptor(0), definitions), dropsUnknown = name == KnownEnumSet.SERIAL_NAME)
            StructureKind.MAP -> TypeShape.MapOf(shapeOf(descriptor.getElementDescriptor(0), definitions), shapeOf(descriptor.getElementDescriptor(1), definitions))
            SerialKind.ENUM, StructureKind.CLASS, StructureKind.OBJECT, PolymorphicKind.SEALED -> {
                val key = definitions.key(descriptor) ?: definitions.claim(descriptor).also { key ->
                    definitions.byKey[key] = when (kind) {
                        SerialKind.ENUM -> TypeDefinition.Enumeration((0 until descriptor.elementsCount).map(descriptor::getElementName))
                        PolymorphicKind.SEALED -> TypeDefinition.Union(descriptor.getElementDescriptor(1).elementDescriptors.map { variant ->
                            Variant(variant.serialName, shapeOf(variant, definitions))
                        }, fallback = definitions.hasFallback(descriptor))
                        else -> TypeDefinition.Object((0 until descriptor.elementsCount).map {
                            Field(descriptor.getElementName(it), shapeOf(descriptor.getElementDescriptor(it), definitions), descriptor.isElementOptional(it))
                        })
                    }
                }
                TypeShape.Ref(key)
            }
            else -> TypeShape.Json
        }
    }
    return if (nullable.isNullable && shape !is TypeShape.Json) TypeShape.Nullable(shape) else shape
}
