package com.lotusstream

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer

/**
 * Lightweight streaming Jackson deserializers that tolerate malformed scalar/object/array polymorphism
 * (e.g. `"poster_url": {}` or `"detail": [{"msg": "..."}]`) directly at the [JsonParser] token level
 * without allocating any `JsonNode` (`ObjectNode` / `ArrayNode` / `TextNode`) trees on the heap.
 */
class RelaxedCleanStringDeserializer : JsonDeserializer<String?>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext?): String? {
        return FastHttpClient.readNullableCleanString(p, p.currentToken)
    }
}

class ApiErrorDetailDeserializer : JsonDeserializer<String?>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext?): String? {
        return readErrorDetailToken(p, p.currentToken)
    }

    private fun readErrorDetailToken(p: JsonParser, tok: JsonToken?): String? {
        return when (tok) {
            null, JsonToken.VALUE_NULL -> null
            JsonToken.VALUE_STRING,
            JsonToken.VALUE_NUMBER_INT,
            JsonToken.VALUE_NUMBER_FLOAT,
            JsonToken.VALUE_TRUE,
            JsonToken.VALUE_FALSE -> p.valueAsString?.trim()?.takeIf { it.isNotEmpty() }
            JsonToken.START_ARRAY -> {
                var extracted: String? = null
                while (true) {
                    val elemTok = p.nextToken() ?: break
                    if (elemTok == JsonToken.END_ARRAY) break
                    if (extracted == null) {
                        extracted = readErrorDetailToken(p, elemTok)
                    } else if (elemTok == JsonToken.START_OBJECT || elemTok == JsonToken.START_ARRAY) {
                        p.skipChildren()
                    }
                }
                extracted
            }
            JsonToken.START_OBJECT -> {
                var msg: String? = null
                while (p.nextToken() != JsonToken.END_OBJECT) {
                    val field = p.currentName ?: continue
                    val valTok = p.nextToken() ?: break
                    if ((field == "msg" || field == "message" || field == "detail") && msg == null) {
                        msg = readErrorDetailToken(p, valTok)
                    } else if (valTok == JsonToken.START_OBJECT || valTok == JsonToken.START_ARRAY) {
                        p.skipChildren()
                    }
                }
                msg
            }
            else -> null
        }
    }
}
