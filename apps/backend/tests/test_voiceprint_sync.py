"""Voiceprint sync tests: norm validation, length, sample_count, replace."""

import math

import pytest
from sqlalchemy import select

from tests.conftest import auth_headers, make_user


def _sync_body(centroid, sample_count=5, model_version="test-v1"):
    return {
        "model_version": model_version,
        "centroid_embedding": centroid,
        "intra_speaker_std": 0.05,
        "sample_count": sample_count,
        "custom_local_phrase_fa": "گوشی قفل شو",
    }


def _unit_vector(n=192, norm=1.0):
    return [norm / math.sqrt(n)] * n


async def test_sync_norm_1_ok(client, db_session):
    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(_unit_vector(norm=1.0)),
        headers=headers,
    )
    assert r.status_code == 200, r.text
    assert r.json()["sample_count"] == 5


async def test_sync_norm_0_5_rejected(client, db_session):
    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(_unit_vector(norm=0.5)),
        headers=headers,
    )
    assert r.status_code == 422, r.text
    assert r.json()["error_code"] == "NORM_OUT_OF_RANGE"


async def test_sync_length_191_rejected(client, db_session):
    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(_unit_vector(n=191)),
        headers=headers,
    )
    assert r.status_code == 422, r.text


async def test_sync_sample_count_2_rejected(client, db_session):
    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    r = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(_unit_vector(), sample_count=2),
        headers=headers,
    )
    assert r.status_code == 422, r.text


async def test_second_sync_replaces_centroid(client, db_session):
    from app.db.models import Voiceprint

    user = await make_user(db_session)
    headers = await auth_headers(client, user.phone_or_email, "TestPass123")
    first = _unit_vector(norm=1.0)
    second = [(-1.0 / math.sqrt(192)) if i == 0 else (1.0 / math.sqrt(192)) for i in range(192)]
    # sanity: both are unit-norm
    assert abs(math.sqrt(sum(x * x for x in second)) - 1.0) < 1e-9

    r1 = await client.post("/api/v1/voiceprint/sync", json=_sync_body(first), headers=headers)
    assert r1.status_code == 200, r1.text
    r2 = await client.post(
        "/api/v1/voiceprint/sync",
        json=_sync_body(second, model_version="test-v2"),
        headers=headers,
    )
    assert r2.status_code == 200, r2.text

    result = await db_session.execute(
        select(Voiceprint).where(Voiceprint.user_id == user.id)
    )
    rows = result.scalars().all()
    assert len(rows) == 1, "second sync must replace, not duplicate, the voiceprint"
    assert rows[0].model_version == "test-v2"
    assert list(rows[0].centroid_embedding) == pytest.approx(second)
