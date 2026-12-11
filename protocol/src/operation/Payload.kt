package kinuvo.protocol.operation

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.descriptors.nonNullOriginal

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
    @Serializable @SerialName("list") data class ListOf(val element: TypeShape) : TypeShape
    @Serializable @SerialName("map") data class MapOf(val key: TypeShape, val value: TypeShape) : TypeShape
    @Serializable @SerialName("nullable") data class Nullable(val of: TypeShape) : TypeShape
}

/** A named type a [TypeShape.Ref] points to. */
@Serializable
sealed interface TypeDefinition {
    @Serializable @SerialName("object") data class Object(val fields: List<Field> = emptyList()) : TypeDefinition
    @Serializable @SerialName("enum") data class Enumeration(val values: List<String>) : TypeDefinition
    /** One of [variants], told apart by the message's class discriminator. */
    @Serializable @SerialName("union") data class Union(val variants: List<Variant>) : TypeDefinition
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

@OptIn(ExperimentalSerializationApi::class)
fun SerialDescriptor.toPayload(): PayloadDescriptor {
    val definitions = Definitions()
    return PayloadDescriptor(shapeOf(this, definitions), definitions.byKey)
}

/** Named types by descriptor equality, which tells `Box<String>` from `Box<Int>` although both are serialized as `Box`. */
private class Definitions {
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
            StructureKind.LIST -> TypeShape.ListOf(shapeOf(descriptor.getElementDescriptor(0), definitions))
            StructureKind.MAP -> TypeShape.MapOf(shapeOf(descriptor.getElementDescriptor(0), definitions), shapeOf(descriptor.getElementDescriptor(1), definitions))
            SerialKind.ENUM, StructureKind.CLASS, StructureKind.OBJECT, PolymorphicKind.SEALED -> {
                val key = definitions.key(descriptor) ?: definitions.claim(descriptor).also { key ->
                    definitions.byKey[key] = when (kind) {
                        SerialKind.ENUM -> TypeDefinition.Enumeration((0 until descriptor.elementsCount).map(descriptor::getElementName))
                        PolymorphicKind.SEALED -> TypeDefinition.Union(descriptor.getElementDescriptor(1).elementDescriptors.map { variant ->
                            Variant(variant.serialName, shapeOf(variant, definitions))
                        })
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
