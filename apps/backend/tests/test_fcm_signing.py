"""FCM signing tests: canonical fields, signature, message shape.

No message is ever sent: build_fcm_message only constructs the object.
"""

from datetime import timedelta

from app.core.security import (
    get_server_public_key_b64,
    verify_canonical_signature,
)
from app.services.fcm import (
    build_fcm_message,
    build_lock_command_fields,
    sign_lock_command,
)


def test_sign_verify_roundtrip_and_expiry():
    issued = 1_700_000_000_000
    fields = build_lock_command_fields(
        device_id="dev-1",
        command_id="cmd-1",
        issued_at_ms=issued,
        nonce_hex="ab" * 32,
        lock_mode="device_admin",
    )
    assert set(fields) == {
        "action",
        "command_id",
        "device_id",
        "issued_at_ms",
        "expires_at_ms",
        "nonce",
        "lock_mode",
    }
    assert fields["action"] == "LOCK_DEVICE_NOW"
    assert fields["issued_at_ms"] == str(issued)
    assert fields["expires_at_ms"] == str(issued + 90_000)

    signature = sign_lock_command(fields)
    assert verify_canonical_signature(
        fields, signature, get_server_public_key_b64()
    )

    tampered = dict(fields, lock_mode="accessibility")
    assert not verify_canonical_signature(
        tampered, signature, get_server_public_key_b64()
    )


def test_fcm_message_is_data_only_high_priority_ttl_60():
    fields = build_lock_command_fields(
        device_id="dev-1",
        command_id="cmd-1",
        issued_at_ms=1_700_000_000_000,
        nonce_hex="ab" * 32,
        lock_mode="accessibility",
    )
    signature = sign_lock_command(fields)
    msg = build_fcm_message(
        fcm_token="fcm-token-xyz", fields=fields, signature=signature
    )
    # Data-only: no notification key.
    assert msg.notification is None
    assert msg.token == "fcm-token-xyz"
    assert msg.data["signature_ed25519"] == signature
    assert msg.data["action"] == "LOCK_DEVICE_NOW"
    assert msg.data["lock_mode"] == "accessibility"
    # Android: high priority, 60 s TTL.
    assert msg.android is not None
    assert msg.android.priority == "high"
    assert msg.android.ttl == timedelta(seconds=60)
