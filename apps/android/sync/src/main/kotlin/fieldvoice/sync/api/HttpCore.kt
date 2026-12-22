package fieldvoice.sync.api

import fieldvoice.core.model.session.FieldVoiceJson
import kotlinx.serialization.KSerializer
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

/**
 * Supplies the access token of one credential slot (12 R5). `AuthManager.tokenSource(slot)` is the real
 * one (T2.5); tests pass a lambda.
 */
fun interface TokenSource {
    /**
     * The slot's current access token, refreshed if needed, or null when the slot is empty (the user must
     * sign in again). Throws [IOException] when the token endpoint can't be reached now (retry later).
     */
    @Throws(IOException::class)
    fun bearer(): String?

    /** [request] with [token] attached. Default `Authorization: Bearer`; `AuthManager.tokenSource` uses its `SenderConstraint` (DPoP, T5.2). */
    fun authorize(request: Request, token: String): Request =
        request.newBuilder().header("Authorization", "Bearer $token").build()
}

/** Marks the client method that implements an OpenAPI `operationId` (checked by OpenApiCoverageTest). */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class ApiOperation(val id: String)

internal val JSON = "application/json".toMediaType()
internal val NDJSON = "application/x-ndjson".toMediaType()
internal val FLAC = "audio/flac".toMediaType()
/** A hardened chunk as the phone stores it (T5.8): FVE1 under the Session key. */
internal val FVE1 = "application/vnd.fieldvoice.fve1".toMediaType()

/** RFC 9530 `Repr-Digest` value for [bytes]: `sha-256=:<base64>:`. */
fun reprDigest(bytes: ByteArray): String =
    "sha-256=:" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)) + ":"

/** Shared plumbing. Blocking: call from a background thread or worker. */
internal class HttpCore(private val base: HttpUrl, private val http: OkHttpClient, private val tokens: TokenSource) {

    fun url(vararg segments: String): HttpUrl =
        base.newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()

    fun <T> json(value: T, serializer: KSerializer<T>): RequestBody =
        FieldVoiceJson.encodeToString(serializer, value).toRequestBody(JSON)

    /**
     * Sends the request with the slot's token ([authenticated] = false: none, for the operations
     * that need no credential: the attestation challenge and guest enrolment). [ok] sees only 2xx responses; everything else, including an undecodable 2xx
     * body, goes to [fail] as an [ApiFailure]. [started] gets the call before it runs (a stream cancels it to stop).
     */
    fun <R> exchange(
        build: Request.Builder.() -> Unit,
        fail: (ApiFailure) -> R,
        ok: (Response) -> R,
        authenticated: Boolean = true,
        started: (Call) -> Unit = {},
    ): R {
        return try {
            val unsigned = Request.Builder().apply(build).build()
            val request = if (!authenticated) unsigned else {
                val token = tokens.bearer() ?: return fail(ApiFailure.NoCredential)
                tokens.authorize(unsigned, token)
            }
            http.newCall(request).also(started).execute().use { r ->
                if (!r.isSuccessful) return fail(failure(r))
                try {
                    ok(r)
                } catch (e: IllegalArgumentException) { // includes SerializationException
                    fail(ApiFailure.BadResponse(r.code, e.message))
                }
            }
        } catch (e: IOException) {
            fail(ApiFailure.Network(e))
        }
    }

    fun failure(r: Response): ApiFailure {
        val body = runCatching { r.body.string() }.getOrNull()
        val problem = body?.takeIf { it.isNotBlank() }?.let {
            runCatching { FieldVoiceJson.decodeFromString(Problem.serializer(), it) }.getOrNull()
        }
        // A 401 that reaches here already went through the slot's authenticator (one refresh and retry).
        if (r.code == 401) return ApiFailure.AuthRequired(problem)
        return ApiFailure.Http(r.code, problem, RetryAfter.parseSeconds(r.header("Retry-After")))
    }

    fun <T> decode(r: Response, serializer: KSerializer<T>): T =
        FieldVoiceJson.decodeFromString(serializer, r.body.string())
}
