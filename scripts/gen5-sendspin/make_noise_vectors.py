#!/usr/bin/env python3
"""Generate Sendspin Noise handshake vectors from a reference implementation.

The vectors are the anti-drift mechanism. Two independent ports (Kotlin for the
TVs and phones, Swift for SendspinKit) must both reproduce these bytes exactly;
neither is allowed to be the source of truth for the other.

WHY THIS SHAPE
--------------
In `Noise_KKpsk2` the client is the **responder**: it reads the server's message 1
and writes message 2. Message 2 is a pure function of

    (remote ephemeral in msg1, both statics, prologue, PSK, the ephemeral we draw)

so if we *record* a real handshake's message 1 and then pin the responder's
ephemeral, the responder's message 2 is fully determined. A port that gets the
prologue, the PSK slot, the token order, or the mixing order wrong produces
different bytes and fails immediately. No RNG control is needed in the port.

The one thing a port cannot derive from a vector is its own ephemeral. We
therefore also pin the ephemeral private key used, and state it in the vector so
a test harness can inject it.

Run:
    python3 scripts/gen5-sendspin/make_noise_vectors.py > vectors/noise/kkpsk2.json
"""
from __future__ import annotations

import base64
import hashlib
import json
import sys
from pathlib import Path

try:
    from noise.connection import Keypair, NoiseConnection
except ImportError:  # pragma: no cover
    sys.exit("noiseprotocol required: pip install noiseprotocol")

PSK_ID_LABEL = b"sendspin-psk-id-v1"
SENTINEL_PSK = hashlib.sha256(b"sendspin-sentinel-psk-v1").digest()

SUITES = {
    "25519_ChaChaPoly_SHA256": b"Noise_KKpsk2_25519_ChaChaPoly_SHA256",
    "25519_AESGCM_SHA256": b"Noise_KKpsk2_25519_AESGCM_SHA256",
}


def _install_ephemeral(conn, priv: bytes, *, initiator: bool, prologue: bytes) -> None:
    """Replace the handshake's local ephemeral with a chosen scalar.

    The library draws its own ephemeral in start_handshake(); the only way to
    pin it is to rebuild the state with our keypair. Every other input is
    already on the connection, so nothing else changes.
    """
    from noise.backends.default.keypairs import KeyPair25519
    from noise.state import HandshakeState

    proto = conn.noise_protocol
    st = proto.handshake_state
    proto.handshake_state = HandshakeState.initialize(
        proto,
        initiator=initiator,
        prologue=prologue,
        s=st.s,
        e=KeyPair25519.from_private_bytes(priv),
        rs=st.rs,
    )
    proto.symmetric_state = proto.handshake_state.symmetric_state


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def psk_id(psk: bytes) -> bytes:
    """psk_id = base64url(SHA-256("sendspin-psk-id-v1" || PSK)) — the spec formula."""
    return hashlib.sha256(PSK_ID_LABEL + psk).digest()


def det(label: bytes) -> bytes:
    """Deterministic 32-byte value from a label. Only for fixed test keypairs."""
    return hashlib.sha256(b"sendspin-vector-v1" + label).digest()


def pub_from_priv(priv: bytes) -> bytes:
    """Derive the X25519 public key for a private scalar."""
    conn = NoiseConnection.from_name(SUITES["25519_ChaChaPoly_SHA256"])
    conn.set_keypair_from_private_bytes(Keypair.STATIC, priv)
    # The library does not expose the static pubkey directly; round-trip via a
    # throwaway handshake would be fragile, so use cryptography directly.
    from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
    from cryptography.hazmat.primitives import serialization

    k = X25519PrivateKey.from_private_bytes(priv)
    return k.public_key().public_bytes(
        encoding=serialization.Encoding.Raw,
        format=serialization.PublicFormat.Raw,
    )


def make_handshake(
    suite: str,
    psk: bytes,
    psk_category: str,
    *,
    label: str,
    pin_server_eph: bytes | None = None,
    pin_client_eph: bytes | None = None,
) -> dict:
    """Record one full KKpsk2 exchange with deterministic keys.

    Returns the bytes a port must reproduce, plus the private keys a port needs
    injected to reproduce them.
    """
    server_static_priv = det(b"server-static-" + label.encode())
    client_static_priv = det(b"client-static-" + label.encode())

    server_static_pub = pub_from_priv(server_static_priv)
    client_static_pub = pub_from_priv(client_static_priv)

    client_init_text = json.dumps(
        {
            "type": "client/init",
            "payload": {
                "client_id": b64u(client_static_pub),
                "suite": suite,
                "version": 1,
            },
        },
        separators=(",", ":"),
        sort_keys=True,
    )
    server_init_text = json.dumps(
        {
            "type": "server/init",
            "payload": {"server_id": b64u(server_static_pub), "version": 1},
        },
        separators=(",", ":"),
        sort_keys=True,
    )

    # Prologue binds the cleartext init exchange to the handshake (spec/session.py).
    prologue = client_init_text.encode() + server_init_text.encode()

    initiator = NoiseConnection.from_name(SUITES[suite])
    initiator.set_keypair_from_private_bytes(Keypair.STATIC, server_static_priv)
    initiator.set_keypair_from_public_bytes(Keypair.REMOTE_STATIC, client_static_pub)
    initiator.set_prologue(prologue)
    initiator.set_psks(psk)
    initiator.set_as_initiator()
    initiator.start_handshake()
    if pin_server_eph is not None:
        _install_ephemeral(initiator, pin_server_eph, initiator=True, prologue=prologue)
    msg1 = bytes(initiator.write_message(b""))
    # Read back the ephemeral the library actually drew, rather than trying to
    # inject one: the recorded key is then guaranteed to be the one in msg1.
    server_ephemeral_priv = initiator.noise_protocol.handshake_state.e.private.private_bytes_raw()

    # The responder's ephemeral is the only non-deterministic input left. Build the
    # handshake state ourselves and hand it the pinned ephemeral, so a port can
    # inject the same scalar and reach byte-identical output.
    responder = NoiseConnection.from_name(SUITES[suite])
    responder.set_keypair_from_private_bytes(Keypair.STATIC, client_static_priv)
    responder.set_keypair_from_public_bytes(Keypair.REMOTE_STATIC, server_static_pub)
    responder.set_prologue(prologue)
    responder.set_psks(psk)
    responder.set_as_responder()
    responder.start_handshake()
    # Keep the state object: the library drops its own reference when the
    # handshake completes, but `e` is populated when msg2 is written.
    if pin_client_eph is not None:
        _install_ephemeral(responder, pin_client_eph, initiator=False, prologue=prologue)
    _rstate = responder.noise_protocol.handshake_state
    responder.read_message(msg1)
    msg2 = bytes(responder.write_message(b""))
    client_ephemeral_priv = _rstate.e.private.private_bytes_raw()
    # Completing the responder's handshake closes its side; the initiator needs
    # msg2 before it can do the same.
    initiator.read_message(msg2)
    handshake_hash = bytes(responder.get_handshake_hash())
    if handshake_hash != bytes(initiator.get_handshake_hash()):
        sys.exit(f"handshake hash disagreement in {label}")

    # Transport messages in BOTH directions, so a port must derive both keys
    # and get the nonce/counter direction right. Named by sender.
    pt_client_to_server = det(b"transport-c2s-" + label.encode())
    pt_server_to_client = det(b"transport-s2c-" + label.encode())
    ct_client_to_server = bytes(responder.encrypt(pt_client_to_server))
    ct_server_to_client = bytes(initiator.encrypt(pt_server_to_client))

    return {
        "name": label,
        "suite": suite,
        "pattern": SUITES[suite].decode(),
        "psk_category": psk_category,
        "psk_hex": psk.hex(),
        "psk_id": b64u(psk_id(psk)),
        "keys": {
            "server_static_priv_hex": server_static_priv.hex(),
            "server_static_pub": b64u(server_static_pub),
            "client_static_priv_hex": client_static_priv.hex(),
            "client_static_pub": b64u(client_static_pub),
            "client_ephemeral_priv_hex": client_ephemeral_priv.hex(),
            "server_ephemeral_priv_hex": server_ephemeral_priv.hex(),
        },
        "wire": {
            "client_init": client_init_text,
            "server_init": server_init_text,
            "prologue_hex": prologue.hex(),
            "msg1_hex": msg1.hex(),
            "msg2_hex": msg2.hex(),
        },
        "expected": {
            "handshake_hash_hex": handshake_hash.hex(),
            "transport": {
                "client_to_server": {
                    "plaintext_hex": pt_client_to_server.hex(),
                    "ciphertext_hex": ct_client_to_server.hex(),
                },
                "server_to_client": {
                    "plaintext_hex": pt_server_to_client.hex(),
                    "ciphertext_hex": ct_server_to_client.hex(),
                },
            },
        },
    }


def main() -> None:
    """Generate vectors with the exchange fully determined by the label.

    Both ephemerals are derived from the label and injected, so every byte of
    the transcript is a pure function of what the vector file states. The
    verification pass re-runs from the recorded scalars and must reproduce the
    bytes; if it does not, generation exits non-zero rather than writing a
    vector that a port could never match.
    """
    suites = list(SUITES)
    handshakes: list[dict] = []
    lt = det(b"long-term-psk")
    for suite in suites:
        handshakes.append(
            make_handshake(
                suite, SENTINEL_PSK, "sn", label=f"sentinel-{suite}",
                pin_server_eph=det(b"server-ephemeral-sentinel-" + suite.encode()),
                pin_client_eph=det(b"client-ephemeral-sentinel-" + suite.encode()),
            )
        )
    for suite in suites:
        handshakes.append(
            make_handshake(
                suite, lt, "lt", label=f"longterm-{suite}",
                pin_server_eph=det(b"server-ephemeral-longterm-" + suite.encode()),
                pin_client_eph=det(b"client-ephemeral-longterm-" + suite.encode()),
            )
        )

    # Self-check: rebuild each exchange from the file's own recorded scalars.
    for h in handshakes:
        again = make_handshake(
            h["suite"], bytes.fromhex(h["psk_hex"]), h["psk_category"], label=h["name"],
            pin_server_eph=bytes.fromhex(h["keys"]["server_ephemeral_priv_hex"]),
            pin_client_eph=bytes.fromhex(h["keys"]["client_ephemeral_priv_hex"]),
        )
        for field in ("msg1_hex", "msg2_hex"):
            if again["wire"][field] != h["wire"][field]:
                sys.exit(f"self-check failed for {h['name']} {field}")
        if again["expected"]["transport"] != h["expected"]["transport"]:
            sys.exit(f"self-check failed for {h['name']} transport keys")

    out = {
        "generator": "make_noise_vectors.py",
        "spec_revision": "2cfe197",
        "note": "Regenerate with scripts/gen5-sendspin/make_noise_vectors.py. "
                "Both ephemerals are derived from the label and pinned, so every byte "
                "below is determined by this file's own contents.",
        "sentinel": {
            "psk_hex": SENTINEL_PSK.hex(),
            "psk_id_b64url": b64u(psk_id(SENTINEL_PSK)),
        },
        "handshakes": handshakes,
    }
    json.dump(out, sys.stdout, indent=2, sort_keys=True)
    sys.stdout.write("\n")


if __name__ == "__main__":
    main()
