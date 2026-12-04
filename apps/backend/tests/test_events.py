"""Event-history tests: newest-first ordering and limit."""

from datetime import datetime, timedelta, timezone

from tests.conftest import make_user_and_device


async def _seed_events(db_session, user_id, device_id, count=3):
    from uuid import UUID

    from app.db.models import LockEvent

    device_uuid = UUID(device_id) if isinstance(device_id, str) else device_id
    base = datetime.now(timezone.utc) - timedelta(minutes=10)
    events = []
    for i in range(count):
        event = LockEvent(
            user_id=user_id,
            device_id=device_uuid,
            trigger_source="remote_voice",
            cosine_score=0.70 + i * 0.01,
            spoof_bonafide_prob=0.90,
            asr_transcript_fa="سپر آبی هفتاد و چهار",
            challenge_matched=True,
            outcome="LOCK_DISPATCHED" if i % 2 == 0 else "REJECTED_SPEAKER",
            created_at=base + timedelta(seconds=i * 10),
        )
        db_session.add(event)
        events.append(event)
    await db_session.commit()
    return events


async def test_events_newest_first_and_limit(client, db_session):
    user, headers, _, device = await make_user_and_device(client, db_session)
    device_id = device["device_id"]
    await _seed_events(db_session, user.id, device_id, count=3)

    r = await client.get(
        "/api/v1/events/",
        params={"device_id": device_id, "limit": 2},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["device_id"] == device_id
    events = data["events"]
    assert len(events) == 2, "limit=2 must return exactly 2 events"
    # Newest first: the last-seeded event (highest cosine) comes first.
    assert events[0]["cosine_score"] == 0.72
    assert events[1]["cosine_score"] == 0.71
    assert events[0]["outcome"] == "LOCK_DISPATCHED"
    assert events[0]["asr_transcript_fa"] == "سپر آبی هفتاد و چهار"
    assert events[0]["spoof_bonafide_prob"] == 0.90
    assert events[0]["challenge_matched"] is True

    r = await client.get(
        "/api/v1/events/",
        params={"device_id": device_id},
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert len(r.json()["events"]) == 3


async def test_events_other_users_device_404(client, db_session):
    _, headers_a, _, _ = await make_user_and_device(client, db_session)
    _, _, _, device_b = await make_user_and_device(client, db_session)
    r = await client.get(
        "/api/v1/events/",
        params={"device_id": device_b["device_id"]},
        headers=headers_a,
    )
    assert r.status_code == 404, r.text
