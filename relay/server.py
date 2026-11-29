import os
import json
from aiohttp import web, WSMsgType

# Pure WebRTC Signaling Server (zero media traffic passes through Render)
# room_id -> { "host": ws, "viewers": set(ws) }
ROOMS = {}

HTML_PATH = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "index.html")


def get_room(room_id: str) -> dict:
    room = ROOMS.get(room_id)
    if room is None:
        room = {"host": None, "viewers": set()}
        ROOMS[room_id] = room
    return room


async def index_handler(request: web.Request) -> web.Response:
    if os.path.exists(HTML_PATH):
        with open(HTML_PATH, "r", encoding="utf-8") as f:
            return web.Response(text=f.read(), content_type="text/html")
    return web.Response(text="Receiver HTML not found", status=404)


async def health_handler(request: web.Request) -> web.Response:
    return web.Response(text="OK", content_type="text/plain")


async def ws_handler(request: web.Request) -> web.WebSocketResponse:
    room_id = request.query.get("room", "").strip()
    role = request.query.get("role", "viewer").strip()
    if not room_id:
        return web.Response(text="Missing room parameter", status=400)

    ws = web.WebSocketResponse(heartbeat=25.0)
    await ws.prepare(request)
    room = get_room(room_id)

    if role == "host":
        room["host"] = ws
        # If viewers are already waiting in the room, notify host immediately
        if room["viewers"]:
            try:
                await ws.send_str(json.dumps({"type": "peer_ready"}))
            except Exception:
                pass
        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    for viewer in list(room["viewers"]):
                        try:
                            await viewer.send_str(msg.data)
                        except Exception:
                            room["viewers"].discard(viewer)
        finally:
            if room.get("host") is ws:
                room["host"] = None
            if not room["viewers"] and room["host"] is None:
                ROOMS.pop(room_id, None)
    else:
        room["viewers"].add(ws)
        if room.get("host"):
            try:
                await room["host"].send_str(json.dumps({"type": "peer_ready"}))
            except Exception:
                pass
        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT and room.get("host"):
                    try:
                        await room["host"].send_str(msg.data)
                    except Exception:
                        pass
        finally:
            room["viewers"].discard(ws)
            if not room["viewers"] and room["host"] is None:
                ROOMS.pop(room_id, None)

    return ws


def create_app() -> web.Application:
    app = web.Application()
    app.router.add_get("/", index_handler)
    app.router.add_get("/health", health_handler)
    app.router.add_get("/ws", ws_handler)
    return app


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    web.run_app(create_app(), host="0.0.0.0", port=port)
