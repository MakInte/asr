package fieldvoice.core.model.session

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

/**
 * The one JSON configuration for the session package and the review bundle (schemas/).
 * snake_case on the wire, optional fields omitted when null, unknown properties ignored on read.
 */
@OptIn(ExperimentalSerializationApi::class)
val FieldVoiceJson: Json = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
    classDiscriminator = "type"
}
