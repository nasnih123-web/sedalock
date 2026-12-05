"""Outbound email via the Resend HTTPS API (no SMTP in this backend).

Only used by the password-reset flow. Fail-closed by design: when the
Resend key or the sender address is not configured, or the send fails,
``send_password_reset_email`` raises and the caller must discard the
reset token it issued -- a token must never stay usable when its email
never went out.
"""

import logging

import httpx

from app.core.config import settings
from app.core.errors import EmailNotConfigured

logger = logging.getLogger(__name__)

_RESEND_API_URL = "https://api.resend.com/emails"
_SEND_TIMEOUT_SECONDS = 15.0


class EmailSendError(Exception):
    """The email provider rejected the send (transport/API failure)."""


def build_password_reset_text(reset_code: str, reset_link: str | None) -> str:
    lines = [
        "بازنشانی رمز عبور SedaLock",
        "",
        "برای بازنشانی رمز عبور حساب خود، کد زیر را در برنامه وارد کنید:",
        "",
        reset_code,
        "",
    ]
    if reset_link is not None:
        lines += [
            "یا روی این لینک بزنید:",
            "",
            reset_link,
            "",
        ]
    lines += [
        "این کد ۱۵ دقیقه اعتبار دارد و فقط یک بار قابل استفاده است.",
        "اگر شما این درخواست را نداده‌اید، این ایمیل را نادیده بگیرید؛ رمز عبور شما تغییر نکرده است.",
    ]
    return "\n".join(lines)


async def send_password_reset_email(
    *,
    to_email: str,
    reset_code: str,
    reset_link: str | None,
) -> None:
    """Send the password-reset email; raises on any failure.

    Raises EmailNotConfigured when the Resend key or sender is missing,
    EmailSendError when the provider rejects the send.
    """
    if not settings.resend_api_key or not settings.email_from:
        raise EmailNotConfigured()
    text = build_password_reset_text(reset_code, reset_link)
    async with httpx.AsyncClient(timeout=_SEND_TIMEOUT_SECONDS) as client:
        response = await client.post(
            _RESEND_API_URL,
            headers={
                "Authorization": f"Bearer {settings.resend_api_key}",
                "Content-Type": "application/json",
            },
            json={
                "from": settings.email_from,
                "to": [to_email],
                "subject": "بازنشانی رمز عبور SedaLock",
                "text": text,
            },
        )
    if response.status_code >= 400:
        logger.error(
            "Resend rejected password-reset email to %s: HTTP %s",
            to_email,
            response.status_code,
        )
        raise EmailSendError(
            f"Resend rejected password-reset email: HTTP {response.status_code}"
        )
