"""SedaLock API application factory."""

import logging
import traceback
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from app.api import auth, devices, events, remote_lock, voiceprint, voiceprint_enroll
from app.core.errors import ApiError

logger = logging.getLogger(__name__)


@asynccontextmanager
async def lifespan(app: FastAPI):
    logger.info("SedaLock API starting up")
    app.state.ml_ready = False
    try:
        # R2 §5: warm up all ML models once, off the event loop, so the
        # first real request does not pay the load cost. A model whose
        # files are not present yet (HF Space: models download in the
        # background on first boot) stays lazy — warm-up logs it and
        # ml_ready stays False until the verifier is actually loadable.
        from app.services.lock_pipeline import warm_up_models

        app.state.ml_ready = await warm_up_models()
        if not app.state.ml_ready:
            logger.error(
                "CAM++ model unavailable — speaker gates will fail closed (503)"
            )
    except ImportError:
        # Speaker verifier module not yet available (delivered separately).
        app.state.ml_ready = False
        logger.error(
            "CAM++ model unavailable — speaker gates will fail closed (503)"
        )
    yield
    logger.info("SedaLock API shutting down")


def create_app() -> FastAPI:
    app = FastAPI(title="SedaLock API", version="0.1.0", lifespan=lifespan)

    @app.exception_handler(ApiError)
    async def api_error_handler(request: Request, exc: ApiError):
        return JSONResponse(status_code=exc.status_code, content=exc.envelope())

    @app.exception_handler(RequestValidationError)
    async def validation_error_handler(
        request: Request, exc: RequestValidationError
    ):
        return JSONResponse(
            status_code=422,
            content={
                "error_code": "VALIDATION_ERROR",
                "message_fa": "ورودی نامعتبر است",
                "details": {"errors": jsonable_encoder(exc.errors())},
            },
        )

    @app.exception_handler(Exception)
    async def generic_error_handler(request: Request, exc: Exception):
        logger.error("Unhandled exception: %s", traceback.format_exc())
        return JSONResponse(
            status_code=500,
            content={
                "error_code": "INTERNAL_ERROR",
                "message_fa": "خطای داخلی سرور",
            },
        )

    @app.get("/health")
    async def health():
        return {"status": "ok", "ml_ready": bool(getattr(app.state, "ml_ready", False))}

    app.include_router(auth.router, prefix="/api/v1")
    app.include_router(devices.router, prefix="/api/v1")
    app.include_router(voiceprint.router, prefix="/api/v1")
    app.include_router(voiceprint_enroll.router, prefix="/api/v1")
    app.include_router(remote_lock.router, prefix="/api/v1")
    app.include_router(events.router, prefix="/api/v1")

    return app


app = create_app()
