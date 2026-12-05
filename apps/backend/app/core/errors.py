"""API error types and the shared error envelope.

The error envelope is {"error_code", "message_fa", "details"?} — details is
omitted when None.
"""


class ApiError(Exception):
    def __init__(
        self,
        status_code: int,
        error_code: str,
        message_fa: str,
        details: dict | None = None,
    ) -> None:
        super().__init__(message_fa)
        self.status_code = status_code
        self.error_code = error_code
        self.message_fa = message_fa
        self.details = details

    def envelope(self) -> dict:
        body: dict = {
            "error_code": self.error_code,
            "message_fa": self.message_fa,
        }
        if self.details is not None:
            body["details"] = self.details
        return body


class ModelNotAvailable(ApiError):
    def __init__(self, model_name: str) -> None:
        super().__init__(
            503,
            "MODEL_UNAVAILABLE",
            f"مدل {model_name} در دسترس نیست",
        )


class FCMNotConfigured(ApiError):
    def __init__(self) -> None:
        super().__init__(
            503,
            "FCM_UNAVAILABLE",
            "سرویس پیام‌رسانی پیکربندی نشده است",
        )


class EmailNotConfigured(ApiError):
    def __init__(self) -> None:
        super().__init__(
            503,
            "EMAIL_UNAVAILABLE",
            "سرویس ایمیل پیکربندی نشده است",
        )
