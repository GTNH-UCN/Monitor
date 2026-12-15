"""只面向固定本机地址的 Minecraft 1.7.10 / FML 兼容性探针。

探针使用整合包状态接口披露的模组版本，仅过滤 GTNH Monitor，再走到 Join Game。
探针不加载客户端模组，也不检验客户端本地注册表或游戏画面。
"""

from __future__ import annotations

from contextlib import contextmanager
import io
import json
import socket
import struct
import time


HOST = "127.0.0.1"
USERNAME = "GtMonSmoke"
MAX_FRAME = 0x1FFFFF


def varint(value: int) -> bytes:
    if not 0 <= value <= 0x7FFFFFFF:
        raise ValueError("VarInt 超出探针支持范围")
    encoded = bytearray()
    while value >= 128:
        encoded.append((value & 127) | 128)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def minecraft_string(value: str) -> bytes:
    data = value.encode("utf-8")
    return varint(len(data)) + data


def exact(stream, count: int) -> bytes:
    data = stream.read(count)
    if len(data) != count:
        raise EOFError("Minecraft 连接在数据包中途关闭")
    return data


def read_varint(stream) -> int:
    value = 0
    for shift in range(0, 35, 7):
        byte = exact(stream, 1)[0]
        value |= (byte & 127) << shift
        if not byte & 128:
            return value
    raise ValueError("收到格式无效的 VarInt")


def read_string(stream, limit: int = MAX_FRAME) -> str:
    count = read_varint(stream)
    if count > limit:
        raise ValueError("Minecraft 字符串超过探针限制")
    return exact(stream, count).decode("utf-8")


def send(connection: socket.socket, packet_id: int, body: bytes = b"") -> None:
    frame = varint(packet_id) + body
    if len(frame) > MAX_FRAME:
        raise ValueError("发送包超过 Minecraft 1.7.10 的限制")
    connection.sendall(varint(len(frame)) + frame)


def receive(stream) -> tuple[int, io.BytesIO]:
    count = read_varint(stream)
    if not 1 <= count <= MAX_FRAME:
        raise ValueError("收到长度无效的 Minecraft 数据包")
    frame = io.BytesIO(exact(stream, count))
    return read_varint(frame), frame


def handshake(connection: socket.socket, port: int, next_state: int) -> None:
    address = HOST + ("\0FML\0" if next_state == 2 else "")
    payload = varint(5) + minecraft_string(address) + struct.pack(">H", port) + varint(next_state)
    send(connection, 0, payload)


def installed_mods(port: int) -> dict[str, str]:
    # Monitor 数据库就绪后，FML 可能还未将模组清单发布到服务端状态包。
    deadline = time.monotonic() + 10
    while True:
        with socket.create_connection((HOST, port), timeout=20) as connection, connection.makefile("rb") as stream:
            handshake(connection, port, 1)
            send(connection, 0)
            packet, payload = receive(stream)
            if packet != 0:
                raise RuntimeError(f"预期 Minecraft 状态包，实际收到 {packet:#x}")
            status = json.loads(read_string(payload))
        information = status.get("modinfo") or {}
        if information or time.monotonic() >= deadline:
            break
        time.sleep(0.5)
    if information.get("type") != "FML":
        raise RuntimeError("服务端状态没有公布 FML 模组清单")
    mods = {entry["modid"]: str(entry["version"]) for entry in information.get("modList", [])}
    if "gtnhmonitor" not in mods or "gregtech" not in mods:
        raise RuntimeError("FML 状态缺少 GTNH Monitor 或 GregTech")
    return mods


def send_custom(connection: socket.socket, channel: str, payload: bytes) -> None:
    if not 1 <= len(payload) < 32767:
        raise ValueError("客户端插件消息超过 Minecraft 1.7.10 的限制")
    send(connection, 0x17, minecraft_string(channel) + struct.pack(">H", len(payload)) + payload)


def receive_custom(frame) -> tuple[str, bytes]:
    channel = read_string(frame, 80)
    length = struct.unpack(">H", exact(frame, 2))[0]
    if length & 0x8000:
        length = (exact(frame, 1)[0] << 15) | (length & 0x7FFF)
    return channel, exact(frame, length)


class JoinedPlayer:
    """保留真实游戏连接，用聊天包发指令并读取服务器传送包。"""

    def __init__(self, connection, stream, mod_count: int):
        self.connection = connection
        self.stream = stream
        self.mod_count = mod_count
        self.dimension = None

    def command(self, command: str) -> None:
        send(self.connection, 0x01, minecraft_string(command))

    def _play_packet(self) -> tuple[int, io.BytesIO]:
        packet, payload = receive(self.stream)
        if packet == 0x00:
            send(self.connection, 0x00, exact(payload, 4))
        if packet == 0x07:
            self.dimension = struct.unpack(">i", exact(payload, 4))[0]
        if packet == 0x40:
            raise RuntimeError("游戏断开连接：" + read_string(payload))
        return packet, payload

    def wait_for_landing(self, expected: tuple[float, float, float], *, dimension: int | None = None) -> None:
        deadline = time.monotonic() + 20
        latest = None
        while time.monotonic() < deadline:
            packet, payload = self._play_packet()
            if packet == 0x08:
                x, eye_y, z, yaw, pitch, on_ground = struct.unpack(">dddff?", exact(payload, 33))
                # 1.7.10 的 S08 使用服务器实体脚部高度加固定眼睛高度。
                latest = (x, eye_y - 1.6200000047683716, z)
                send(self.connection, 0x06,
                     struct.pack(">ddddff?", x, latest[1], eye_y, z, yaw, pitch, on_ground))
                if (dimension is None or dimension == self.dimension) and all(
                        abs(left - right) < 0.001 for left, right in zip(latest, expected)):
                    return
        raise TimeoutError(f"未收到目标位置传送包：预期 {dimension}/{expected}，最近位置 {self.dimension}/{latest}")

    def wait_for_chat(self, text: str) -> None:
        deadline = time.monotonic() + 20
        last = None
        while time.monotonic() < deadline:
            packet, payload = self._play_packet()
            if packet == 0x02:
                # 将 JSON 中的中文转义还原，兼容 Minecraft 文本组件的不同序列化形式。
                last = json.dumps(json.loads(read_string(payload)), ensure_ascii=False)
                if text in last:
                    return
        raise TimeoutError(f"未收到聊天提示 {text!r}，最近提示 {last!r}")


@contextmanager
def joined_without_monitor(port: int, username: str = USERNAME):
    mods = installed_mods(port)
    del mods["gtnhmonitor"]
    mod_list = b"\x02" + varint(len(mods)) + b"".join(
        minecraft_string(mod_id) + minecraft_string(version) for mod_id, version in sorted(mods.items())
    )
    with socket.create_connection((HOST, port), timeout=20) as connection, connection.makefile("rb") as stream:
        handshake(connection, port, 2)
        send(connection, 0, minecraft_string(username))
        packet, payload = receive(stream)
        if packet == 0:
            raise RuntimeError("Minecraft 拒绝登录：" + read_string(payload))
        if packet == 1:
            raise RuntimeError("登录需要在线账号，不能在这个实例上运行离线 FML 探针")
        if packet != 2:
            raise RuntimeError(f"预期 Minecraft 登录成功包，实际收到 {packet:#x}")

        latest = "登录成功"
        saw_server_mod_list = False
        deadline = time.monotonic() + 75
        while time.monotonic() < deadline:
            packet, payload = receive(stream)
            if packet == 1:
                if not saw_server_mod_list:
                    raise RuntimeError("收到 Join Game，但没有完成 FML 模组列表交换")
                yield JoinedPlayer(connection, stream, len(mods))
                return
            if packet == 0x40:
                raise RuntimeError("FML 在" + latest + "后拒绝连接：" + read_string(payload))
            if packet != 0x3F:
                continue
            channel, data = receive_custom(payload)
            if channel != "FML|HS" or not data:
                continue
            opcode = data[0]
            if opcode == 0 and len(data) >= 2:
                latest = "收到 FML ServerHello"
                send_custom(connection, "REGISTER", b"FML|HS\0FML")
                send_custom(connection, "FML|HS", bytes((1, data[1])))
                send_custom(connection, "FML|HS", mod_list)
            elif opcode == 2:
                saw_server_mod_list = True
                latest = "收到 FML 服务端模组列表"
                send_custom(connection, "FML|HS", b"\xff\x02")
            elif opcode == 3:
                latest = "收到 FML 注册表映射"
                send_custom(connection, "FML|HS", b"\xff\x03")
            elif opcode == 255 and len(data) == 2 and data[1] in (2, 3):
                latest = f"收到 FML 服务端 ACK {data[1]}"
                send_custom(connection, "FML|HS", bytes((255, data[1] + 2)))
        raise TimeoutError("等待 FML Join Game 超时，最后阶段：" + latest)


def probe_without_monitor(port: int) -> int:
    with joined_without_monitor(port) as player:
        return player.mod_count
