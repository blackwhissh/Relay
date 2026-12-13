"""Run with python server.py. Only the loopback interface is served."""

import hashlib
import hmac
import os
import secrets
import threading
import time
import webbrowser
from collections import deque
from contextlib import asynccontextmanager
from getpass import getpass

from fastapi import FastAPI, Request, HTTPException, Response
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import Field, ValidationError
from starlette.middleware.trustedhost import TrustedHostMiddleware
import uvicorn
import board
import github_sync

secure = bool(os.getenv("RELAY_HOST"))
failed = deque()
auth_lock = threading.Lock()
cookie = "__Host-relay" if secure else "relay_session"


@asynccontextmanager
async def lifespan(app):
    stop = threading.Event()
    thread = threading.Thread(target=github_sync.scheduler, args=(stop,), daemon=True)
    thread.start()
    yield
    stop.set()
    github_sync.wake.set()


app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)
app.add_middleware(
    TrustedHostMiddleware,
    allowed_hosts=["localhost", "127.0.0.1"]
    + ([os.environ["RELAY_HOST"]] if secure else []),
)
app.mount("/ui", StaticFiles(directory=board.ROOT / "ui"), name="ui")


@app.middleware("http")
async def protection(request, call_next):
    if request.method not in ("GET", "HEAD"):
        origin = request.headers.get("origin", "")
        expected = (
            "https://" + os.environ["RELAY_HOST"]
            if secure
            else "http://" + request.headers.get("host", "")
        )
        if request.headers.get("x-relay") != "1" or (origin and origin != expected):
            return JSONResponse({"detail": "Invalid origin"}, status_code=403)
    response = await call_next(request)
    response.headers["Content-Security-Policy"] = (
        "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'; object-src 'none'"
    )
    response.headers["Cache-Control"] = "no-store"
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["Referrer-Policy"] = "no-referrer"
    return response


def digest(password, salt):
    return hashlib.scrypt(
        password.encode(),
        salt=bytes.fromhex(salt),
        n=2**15,
        r=8,
        p=3,
        maxmem=96 * 1024 * 1024,
    ).hex()


def password(value):
    if len(value) < 12 or len(value) > 256:
        raise ValueError("Choose 12–256 characters.")
    salt = secrets.token_hex(16)
    with board.connection() as db:
        board.put(db, "account", {"salt": salt, "hash": digest(value, salt)})
        board.put(db, "sessions", {})


def session(request):
    return hashlib.sha256(request.cookies.get(cookie, "").encode()).hexdigest()


def require(request):
    with board.connection() as db:
        valid = board.get(db, "sessions", {}).get(session(request), 0) > time.time()
    if not valid:
        raise HTTPException(401, "Sign in to your workspace.")


@app.get("/")
def index():
    return FileResponse(board.ROOT / "ui" / "index.html")


@app.post("/login")
def login(request: Request, response: Response, body: dict):
    with auth_lock, board.connection() as db:
        now = time.time()
        while failed and failed[0] < now - 120:
            failed.popleft()
        if len(failed) >= 8:
            raise HTTPException(429, "Too many attempts. Try again in two minutes.")
        acct = board.get(db, "account")
        pwd = body.get("password")
        if (
            not acct
            or not isinstance(pwd, str)
            or len(pwd) > 256
            or not hmac.compare_digest(acct["hash"], digest(pwd, acct["salt"]))
        ):
            failed.append(now)
            raise HTTPException(401, "Incorrect passphrase.")
        failed.clear()
        sid = secrets.token_urlsafe(32)
        db.execute("BEGIN IMMEDIATE")
        sessions = {k: v for k, v in board.get(db, "sessions", {}).items() if v > now}
        sessions[hashlib.sha256(sid.encode()).hexdigest()] = now + 604800
        board.put(db, "sessions", sessions)
        response.set_cookie(
            cookie, sid, httponly=True, secure=secure, samesite="strict", max_age=604800
        )
    return {"ok": True}


@app.post("/logout")
def logout(request: Request, response: Response):
    with board.connection() as db:
        db.execute("BEGIN IMMEDIATE")
        sessions = board.get(db, "sessions", {})
        sessions.pop(session(request), None)
        board.put(db, "sessions", sessions)
    response.delete_cookie(cookie, secure=secure, httponly=True, samesite="strict")
    return {"ok": True}


@app.get("/board")
def state(request: Request):
    require(request)
    return board.present(board.read())


class Change(board.Model):
    version: int
    op: str
    key: str = ""
    tid: str = ""
    values: dict = Field(default_factory=dict)
    ids: list[str] = Field(default_factory=list)


@app.post("/change")
def update(request: Request, data: Change):
    require(request)
    try:
        result = board.modify(
            lambda b: board.action(b, **data.model_dump(exclude={"version"})),
            data.version,
        )
    except board.Conflict as e:
        raise HTTPException(409, str(e))
    except ValidationError as e:
        err = e.errors()[0]
        raise HTTPException(
            422, " ".join(str(x) for x in err["loc"]) + " " + err["msg"]
        )
    except ValueError as e:
        raise HTTPException(400, str(e))
    if data.op in ("new", "project"):
        github_sync.wake.set()
    return board.present(result)


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser()
    parser.add_argument("--reset-password", action="store_true")
    parser.add_argument("--open", action="store_true")
    parser.add_argument("--port", default=8765, type=int)
    args = parser.parse_args()
    with board.connection() as db:
        setup = args.reset_password or not board.get(db, "account")
    if setup:
        print("Set a private Relay passphrase (12–256 characters). Input is hidden.")
        while True:
            first = getpass("Passphrase: ")
            if not 12 <= len(first) <= 256 or getpass("Repeat: ") != first:
                print("Check the length and enter the same passphrase twice.")
                continue
            password(first)
            del first
            break
    if args.open and not secure:
        threading.Timer(
            1.0, lambda: webbrowser.open(f"http://127.0.0.1:{args.port}")
        ).start()
    uvicorn.run(
        app, host="127.0.0.1", port=args.port, access_log=False, proxy_headers=False
    )
