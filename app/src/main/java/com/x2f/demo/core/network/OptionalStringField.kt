package com.x2f.demo.core.network

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A string field that tells "absent" from an explicit `null` (web `view.deleteAt !== undefined`): an older API that sends
 * no field at all must change nothing, while `null` means "no date". The field's default is [Absent]; its descriptor is
 * nullable, so X2fJson's `coerceInputValues` never turns an explicit `null` into the default.
 */
@Serializable(with = OptionalStringFieldSerializer::class)
sealed interface OptionalStringField {
    val value: String?

    data object Absent : OptionalStringField {
        override val value: String? get() = null
    }

    data class Present(override val value: String?) : OptionalStringField
}

@OptIn(ExperimentalSerializationApi::class)
object OptionalStringFieldSerializer : KSerializer<OptionalStringField> {
    override val descriptor: SerialDescriptor = String.serializer().nullable.descriptor

    override fun deserialize(decoder: Decoder): OptionalStringField =
        if (decoder.decodeNotNullMark()) OptionalStringField.Present(decoder.decodeString()) else OptionalStringField.Present(decoder.decodeNull())

    override fun serialize(encoder: Encoder, value: OptionalStringField) {
        val s = value.value
        if (s == null) encoder.encodeNull() else encoder.encodeString(s)
    }
}
