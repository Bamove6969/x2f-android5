package com.x2f.demo.core.auth

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialInterruptedException
import androidx.credentials.exceptions.CreateCredentialNoCreateOptionException
import androidx.credentials.exceptions.CreateCredentialProviderConfigurationException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException

/**
 * The one place the app touches `androidx.credentials.CredentialManager`, kept behind an interface so
 * the ceremony logic (option checks, response checks, error mapping) runs in JVM unit tests.
 *
 * Implementations return the provider's response JSON or throw the Credential Manager exception
 * unchanged; [AndroidCredentialPasskeyAuthenticator] maps it.
 */
interface CredentialManagerSeam {
    /** `createCredential(CreatePublicKeyCredentialRequest(requestJson))` → `registrationResponseJson`. */
    suspend fun createPasskey(requestJson: String): String

    /** `getCredential(GetCredentialRequest(GetPublicKeyCredentialOption(requestJson)))` → `authenticationResponseJson`. */
    suspend fun getPasskey(requestJson: String): String
}

/** No Activity to anchor the Credential Manager sheet on (the UI is not in the foreground). */
class NoActivityForCredentialsException : IllegalStateException("No foreground Activity for Credential Manager")

/** The provider answered `getCredential` with something other than a [PublicKeyCredential]. */
class UnexpectedCredentialTypeException(val credentialType: String) : IllegalStateException("Unexpected credential type")

/**
 * The real [CredentialManagerSeam]. [activityProvider] must give the foreground Activity: Credential
 * Manager shows its sheet over it and refuses a non-Activity context on many versions.
 * `credentials-play-services-auth` supplies the provider below Android 14.
 */
class AndroidCredentialManagerSeam(
    private val activityProvider: () -> Context?,
) : CredentialManagerSeam {

    override suspend fun createPasskey(requestJson: String): String {
        val context = activityProvider() ?: throw NoActivityForCredentialsException()
        val response = CredentialManager.create(context).createCredential(
            context,
            CreatePublicKeyCredentialRequest(requestJson = requestJson),
        )
        return (response as? CreatePublicKeyCredentialResponse)?.registrationResponseJson
            ?: throw UnexpectedCredentialTypeException(response.type)
    }

    override suspend fun getPasskey(requestJson: String): String {
        val context = activityProvider() ?: throw NoActivityForCredentialsException()
        val response = CredentialManager.create(context).getCredential(
            context,
            GetCredentialRequest(listOf(GetPublicKeyCredentialOption(requestJson = requestJson))),
        )
        val credential = response.credential
        return (credential as? PublicKeyCredential)?.authenticationResponseJson
            ?: throw UnexpectedCredentialTypeException(credential.type)
    }
}

/**
 * Maps Credential Manager exceptions to [PasskeyOutcome]. Only exception *types* are kept: a
 * provider's message can quote request data, so it is never copied into an outcome or a log.
 */
object PasskeyErrorMapper {

    fun fromCreate(e: CreateCredentialException): PasskeyOutcome = when (e) {
        is CreateCredentialCancellationException -> PasskeyOutcome.Cancelled
        is CreateCredentialInterruptedException -> PasskeyOutcome.Interrupted
        is CreateCredentialNoCreateOptionException -> PasskeyOutcome.Unavailable("no-create-option")
        is CreateCredentialProviderConfigurationException -> PasskeyOutcome.Unavailable("provider-configuration")
        is CreateCredentialUnsupportedException -> PasskeyOutcome.Unavailable("unsupported")
        is CreatePublicKeyCredentialDomException -> PasskeyOutcome.DomError(domErrorName(e.domError.type))
        else -> PasskeyOutcome.Failed(e.type)
    }

    fun fromGet(e: GetCredentialException): PasskeyOutcome = when (e) {
        is GetCredentialCancellationException -> PasskeyOutcome.Cancelled
        is NoCredentialException -> PasskeyOutcome.NoCredential
        is GetCredentialInterruptedException -> PasskeyOutcome.Interrupted
        is GetCredentialProviderConfigurationException -> PasskeyOutcome.Unavailable("provider-configuration")
        is GetCredentialUnsupportedException -> PasskeyOutcome.Unavailable("unsupported")
        is GetPublicKeyCredentialDomException -> PasskeyOutcome.DomError(domErrorName(e.domError.type))
        else -> PasskeyOutcome.Failed(e.type)
    }

    /** Anything else a seam threw (coroutine cancellation is rethrown by the caller, never mapped). */
    fun fromOther(e: Throwable): PasskeyOutcome = when (e) {
        is CreateCredentialException -> fromCreate(e)
        is GetCredentialException -> fromGet(e)
        is NoActivityForCredentialsException -> PasskeyOutcome.Unavailable("no-activity")
        is UnexpectedCredentialTypeException -> PasskeyOutcome.Failed("unexpected-credential-type")
        else -> PasskeyOutcome.Failed(e.javaClass.simpleName.ifEmpty { "unknown" })
    }

    /**
     * `androidx.credentials.TYPE_INVALID_STATE_ERROR` → `InvalidStateError`, the WebAuthn DOMException
     * name. An unrecognised shape is returned unchanged.
     */
    fun domErrorName(type: String): String {
        val core = type.removePrefix("androidx.credentials.TYPE_").removeSuffix("_ERROR")
        if (core == type || core.isEmpty()) return type
        return core.split('_').filter { it.isNotEmpty() }
            .joinToString("") { part -> part.lowercase().replaceFirstChar { it.uppercase() } } + "Error"
    }
}

/**
 * Real passkey registration and sign-in through `androidx.credentials.CredentialManager`.
 *
 * The server's options JSON goes to Credential Manager unchanged; the platform writes
 * `clientDataJSON.origin = android:apk-key-hash:<b64url sha256 of the signing cert>` itself (an app
 * cannot choose it), and the API accepts it only when listed in `X2F_ANDROID_APK_KEY_HASHES`
 * (apps/api/src/auth/androidOrigins.ts). The RP ID stays the site's, and the RP ID host must serve
 * `/.well-known/assetlinks.json` naming this app (assetLinks.ts), or Android refuses the request.
 *
 * Before an answer is returned it is checked against the options it answers ([PasskeyJson]); a
 * mismatch is [PasskeyOutcome.InvalidResponse] and nothing is sent. Nothing here logs or stores the
 * options or the response.
 *
 * @param expectedOrigin when set (e.g. from [AndroidApkOrigin.origins]), the clientDataJSON origin must
 *   equal it; null leaves the origin to the server, which is the verifier either way.
 */
class AndroidCredentialPasskeyAuthenticator(
    private val credentials: CredentialManagerSeam,
    private val expectedOrigin: String? = null,
) : PasskeyAuthenticator {

    /** Convenience for the app: the real Credential Manager over the foreground Activity. */
    constructor(activityProvider: () -> Context?, expectedOrigin: String? = null) :
        this(AndroidCredentialManagerSeam(activityProvider), expectedOrigin)

    override suspend fun getAssertion(requestOptionsJson: String): PasskeyOutcome =
        assertion(requestOptionsJson, expectedOrigin)

    override suspend fun createCredential(creationOptionsJson: String): PasskeyOutcome =
        registration(creationOptionsJson, expectedOrigin)

    override suspend fun authenticate(request: PasskeyChallengeRequest, origin: String): PasskeyAssertionPayload {
        val outcome = assertion(PasskeyJson.requestOptionsJson(request), origin.takeIf { it.isNotBlank() })
        val success = outcome as? PasskeyOutcome.Success ?: throw PasskeyCeremonyException(outcome)
        val parsed = PasskeyJson.parseObject(success.responseJson)?.let(PasskeyJson::assertionPayload)
        return parsed ?: throw PasskeyCeremonyException(PasskeyOutcome.InvalidResponse(PasskeyJson.ResponseProblem.MALFORMED.code))
    }

    override suspend fun register(
        request: PasskeyChallengeRequest,
        userDisplayName: String,
        origin: String,
    ): PasskeyRegistrationPayload {
        if (request.userId.isNullOrBlank()) throw PasskeyCeremonyException(PasskeyOutcome.InvalidOptions)
        val outcome = registration(PasskeyJson.creationOptionsJson(request, userDisplayName), origin.takeIf { it.isNotBlank() })
        val success = outcome as? PasskeyOutcome.Success ?: throw PasskeyCeremonyException(outcome)
        val parsed = PasskeyJson.parseObject(success.responseJson)?.let(PasskeyJson::registrationPayload)
        return parsed ?: throw PasskeyCeremonyException(PasskeyOutcome.InvalidResponse(PasskeyJson.ResponseProblem.MALFORMED.code))
    }

    private suspend fun assertion(optionsJson: String, origin: String?): PasskeyOutcome {
        PasskeyJson.requestOptions(optionsJson) ?: return PasskeyOutcome.InvalidOptions
        val responseJson = try {
            credentials.getPasskey(optionsJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GetCredentialException) {
            return PasskeyErrorMapper.fromGet(e)
        } catch (e: Exception) {
            return PasskeyErrorMapper.fromOther(e)
        }
        return when (val checked = PasskeyJson.checkAssertion(optionsJson, responseJson, origin)) {
            is PasskeyJson.Checked.Ok -> PasskeyOutcome.Success(checked.response.toString())
            is PasskeyJson.Checked.Refused -> PasskeyOutcome.InvalidResponse(checked.problem.code)
        }
    }

    private suspend fun registration(optionsJson: String, origin: String?): PasskeyOutcome {
        PasskeyJson.creationOptions(optionsJson) ?: return PasskeyOutcome.InvalidOptions
        val responseJson = try {
            credentials.createPasskey(optionsJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CreateCredentialException) {
            return PasskeyErrorMapper.fromCreate(e)
        } catch (e: Exception) {
            return PasskeyErrorMapper.fromOther(e)
        }
        return when (val checked = PasskeyJson.checkRegistration(optionsJson, responseJson, origin)) {
            is PasskeyJson.Checked.Ok -> PasskeyOutcome.Success(checked.response.toString())
            is PasskeyJson.Checked.Refused -> PasskeyOutcome.InvalidResponse(checked.problem.code)
        }
    }
}

/**
 * This app's own WebAuthn origin(s), `android:apk-key-hash:<b64url sha256 of each signing cert>`: the
 * exact strings the server needs in `X2F_ANDROID_APK_KEY_HASHES` (a debug build is signed with the
 * debug keystore and so has its own). Public certificate data only.
 */
object AndroidApkOrigin {

    fun origins(context: Context): List<String> = signingCertificates(context).map { cert ->
        PasskeyOriginHelper.computeAndroidApkOrigin(MessageDigest.getInstance("SHA-256").digest(cert))
    }

    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION")
    private fun signingCertificates(context: Context): List<ByteArray> {
        val pm = context.packageManager
        val pkg = context.packageName
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return emptyList()
            info.apkContentsSigners.map { it.toByteArray() }
        } else {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures.orEmpty().map { it.toByteArray() }
        }
    }
}
