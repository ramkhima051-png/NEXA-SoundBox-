FROM python:3.11-slim AS base

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    SERVICE_ROLE=api \
    PORT=8000

WORKDIR /app

# Create non-root user early
RUN addgroup --system nexa && adduser --system --ingroup nexa nexa

# Install API dependencies by default; worker image can pass --build-arg INSTALL_API_DEPS=0
ARG INSTALL_API_DEPS=1
COPY requirements-api.txt requirements-worker.txt ./
RUN if [ "$INSTALL_API_DEPS" = "1" ]; then \
        pip install -r requirements-api.txt; \
    else \
        pip install -r requirements-worker.txt; \
    fi

COPY common.py db_router.py enterprise.py main.py observability.py security_v2.py worker.py schema.sql ./

RUN chown -R nexa:nexa /app
USER nexa

EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD python -c "import os, time, json, urllib.request; role=os.getenv('SERVICE_ROLE','api'); \
hb=os.getenv('WORKER_HEARTBEAT_FILE',''); \
exit(0 if (role=='api' and urllib.request.urlopen(f'http://127.0.0.1:{os.getenv(\"PORT\",\"8000\")}/health', timeout=3).status==200) \
or (role=='worker' and hb and os.path.isfile(hb) and (time.time()-json.load(open(hb)).get('ts',0))<120) \
or (role=='worker' and not hb) else 1)"

CMD ["sh", "-c", "if [ \"$SERVICE_ROLE\" = \"worker\" ]; then exec python -u worker.py; else exec uvicorn main:app --host 0.0.0.0 --port ${PORT:-8000} --proxy-headers; fi"]
