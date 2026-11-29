import os
import json
from aiohttp import web, WSMsgType

# Room registry: room_id -> { "host": ws, "viewers": set(ws), "init_meta": str, "init_bin": bytes, "last_jpeg": bytes }
ROOMS = {}

HTML_PATH = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "index.html")


def get_room(room_id: str) -> dict:
    room = ROOMS.get(room_id)
    if room is None:
        room = {
            "host": None,
            "viewers": set(),
            "init_meta": None,
            "init_bin": None,
            "last_jpeg": None,
        }
        ROOMS[room_id] = room
    return room


async def index_handler(request: web.Request) -> web.Response:
    if os.path.exists(HTML_PATH):
        with open(HTML_PATH, "r", encoding="utf-8") as f:
            return web.Response(text=f.read(), content_type="text/html")
    return web.Response(text="Receiver HTML not found", status=404)


async def frame_handler(request: web.Request) -> web.Response:
    room_id = request.query.get("room", "").strip()
    room = ROOMS.get(room_id)
    if not room or not room.get("last_jpeg"):
        return web.Response(status=204)
    return web.Response(
        body=room["last_jpeg"],
        content_type="image/jpeg",
        headers={"Cache-Control": "no-cache, no-store, must-revalidate"},
    )


async def ws_handler(request: web.Request) -> web.WebSocketResponse:
    room_id = request.query.get("room", "").strip()
    role = request.query.get("role", "viewer").strip()
    if not room_id:
        return web.Response(text="Missing room parameter", status=400)

    ws = web.WebSocketResponse(max_msg_size=8 * 1024 * 1024)
    await ws.prepare(request)
    room = get_room(room_id)

    if role == "host":
        room["host"] = ws
        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        data = json.loads(msg.data)
                        if data.get("type") == "init":
                            room["init_meta"] = msg.data
                            room["init_bin"] = None
                    except Exception:
                        pass
                    for viewer in list(room["viewers"]):
                        try:
                            await viewer.send_str(msg.data)
                        except Exception:
                            room["viewers"].discard(viewer)
                elif msg.type == WSMsgType.BINARY:
                    payload = msg.data
                    if not payload:
                        continue
                    pkt_type = payload[0]
                    if pkt_type == 0x03:
                        # Legacy JPEG frame cached for /frame.jpg?room=XXXX
                        room["last_jpeg"] = payload[1:]
                        continue
                    if pkt_type == 0x01 and room["init_meta"] and room["init_bin"] is None:
                        room["init_bin"] = payload
                    for viewer in list(room["viewers"]):
                        try:
                            await viewer.send_bytes(payload)
                        except Exception:
                            room["viewers"].discard(viewer)
        finally:
            if room.get("host") is ws:
                room["host"] = None
                room["init_meta"] = None
                room["init_bin"] = None
                room["last_jpeg"] = None
            if not room["viewers"] and room["host"] is None:
                ROOMS.pop(room_id, None)
    else:
        room["viewers"].add(ws)
        try:
            if room.get("init_meta"):
                await ws.send_str(room["init_meta"])
            if room.get("init_bin"):
                await ws.send_bytes(room["init_bin"])
            if room.get("host"):
                try:
                    await room["host"].send_str(json.dumps({"type": "need_keyframe"}))
                except Exception:
                    pass
            async for msg in ws:
                if msg.type == WSMsgType.TEXT and room.get("host"):
                    try:
                        await room["host"].send_str(msg.data)
                    except Exception:
                        pass
        finally:
            room["viewers"].discard(ws)
            if not room["viewers"] and room.get("host") is None:
                ROOMS.pop(room_id, None)

    return ws


def create_app() -> web.Application:
    app = web.Application()
    app.router.add_get("/", index_handler)
    app.router.add_get("/frame.jpg", frame_handler)
    app.router.add_get("/ws", ws_handler)
    return app


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    web.run_app(create_app(), host="0.0.0.0", port=port)
