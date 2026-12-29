package com.sendspin.core

import android.content.Context
import co.ecohash.sendspin.noise.X25519Identity
import com.sendspin.logging.SpinLog

/**
 * Persistent Curve25519 identity for the Noise_KKpsk2 handshake.
 *
 * The 43-char base64url public key ([X25519Identity.peerId]) is what the server
 * keys the encrypted player entity on, so it must survive reboots and app
 * updates exactly like the legacy client_id does. Stored as the base64url
 * *private* key in the shared [SendspinClientId.PREFS] prefs file (that file is
 * already in the Auto Backup rules, so a reinstall on the same Google account
 * restores it).
 *
 * Deliberately a SEPARATE key from [SendspinClientId.KEY_CLIENT_ID]: the two
 * ids mint two different Music Assistant players, and writing a 43-char peer id
 * into `client_id` would make a plaintext hello claim an encrypted identity,
 * which aiosendspin's `_admit_legacy_client_id` rejects outright.
 */
internal object NoiseIdentityStore {

    private const val TAG = "NoiseIdentityStore"

    /** 32-byte X25519 private key, base64url without padding. */
    const val KEY_PRIV = "noise_identity_secret"

    fun load(context: Context): X25519Identity {
        val prefs = context.applicationContext
            .getSharedPreferences(SendspinClientId.PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_PRIV, null)
        if (!existing.isNullOrBlank()) {
            return try {
                val identity = X25519Identity.fromPrivateB64u(existing)
                checkPeerId(identity)
                identity
            } catch (e: Exception) {
                // Corrupt value would otherwise wedge every connection; mint a
                // fresh identity (new MA player) rather than crash the client.
                SpinLog.e(TAG, "Stored Noise identity unreadable (${e.message}) — minting a new one", e)
                mint(prefs)
            }
        }
        return mint(prefs)
    }

    private fun mint(prefs: android.content.SharedPreferences): X25519Identity {
        val identity = X25519Identity.generate()
        checkPeerId(identity)
        prefs.edit().putString(KEY_PRIV, identity.privateB64u).commit()
        SpinLog.i(TAG, "Generated Noise identity peer_id=${identity.peerId}")
        return identity
    }

    private fun checkPeerId(identity: X25519Identity) {
        require(identity.peerId.length == 43 && ':' !in identity.peerId) {
            "bad Noise peer id shape"
        }
    }
}
