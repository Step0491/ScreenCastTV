import os
import json
import uuid
from aiohttp import web, WSMsgType

# Pure WebRTC Signaling Server (state-of-the-art 1-to-N peerId routing, zero media relay load)
# room_id -> { "host": ws | None, "viewers": { peer_id: ws } }
ROOMS = {}

HTML_PATH = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "index.html")


def get_room(room_id: str) -> dict:
    room = ROOMS.get(room_id)
    if room is None:
        room = {"host": None, "viewers": {}}
        ROOMS[room_id] = room
    return room


async def safe_send(ws: web.WebSocketResponse, payload: dict) -> bool:
    try:
        await ws.send_str(json.dumps(payload))
        return True
    except Exception:
        return False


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

    ws = web.WebSocketResponse(heartbeat=20.0)
    await ws.prepare(request)
    room = get_room(room_id)

    if role == "host":
        old_host = room.get("host")
        if old_host is not None and old_host is not ws:
            try:
                await old_host.close()
            except Exception:
                pass
        room["host"] = ws

        # Notify host about every viewer already waiting in the room
        for peer_id, viewer_ws in list(room["viewers"].items()):
            await safe_send(viewer_ws, {"type": "host_online"})
            await safe_send(ws, {"type": "peer_joined", "peerId": peer_id})

        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    data = json.loads(msg.data)
                except Exception:
                    continue
                target_id = data.get("peerId")
                if target_id and target_id in room["viewers"]:
                    await safe_send(room["viewers"][target_id], data)
                else:
                    for peer_id, viewer_ws in list(room["viewers"].items()):
                        if not await safe_send(viewer_ws, data):
                            room["viewers"].pop(peer_id, None)
        finally:
            if room.get("host") is ws:
                room["host"] = None
                for viewer_ws in list(room["viewers"].values()):
                    await safe_send(viewer_ws, {"type": "host_offline"})
            if not room["viewers"] and room["host"] is None:
                ROOMS.pop(room_id, None)
    else:
        peer_id = uuid.uuid4().hex[:10]
        room["viewers"][peer_id] = ws
        await safe_send(ws, {"type": "welcome", "peerId": peer_id, "hostOnline": room.get("host") is not None})

        host_ws = room.get("host")
        if host_ws is not None:
            await safe_send(host_ws, {"type": "peer_joined", "peerId": peer_id})

        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    data = json.loads(msg.data)
                except Exception:
                    continue
                data["peerId"] = peer_id
                current_host = room.get("host")
                if current_host is not None:
                    if data.get("type") == "renegotiate":
                        await safe_send(current_host, {"type": "peer_joined", "peerId": peer_id})
                    else:
                        await safe_send(current_host, data)
        finally:
            room["viewers"].pop(peer_id, None)
            current_host = room.get("host")
            if current_host is not None:
                await safe_send(current_host, {"type": "peer_left", "peerId": peer_id})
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
