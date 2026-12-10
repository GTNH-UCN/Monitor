#!/usr/bin/env python3
"""从现有 Oracle 导出生成可独立部署的监控显示包。需要 Python 3.10+ 和 Pillow 12.2.0。"""

import argparse
from contextlib import closing
import hashlib
import io
from itertools import chain, islice
import json
import mmap
import re
import sqlite3
import struct
import tempfile
from pathlib import Path


PACK_VERSION = "2.9.2"
ICON_SIZE = 64
ICON_PADDING = 2
SAFE_ICON = re.compile(r"[A-Za-z0-9_.-]{1,120}\.png\Z")
RESOURCE_START = re.compile(rb'\{"kind"\s*:\s*"(?:item|fluid)"\s*,')
NUMBER = re.compile(r"-?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?([bBsSlLfFdD]?)")
KEY = re.compile(r"[A-Za-z0-9_.+-]+")
CHINESE_TEXT = re.compile(r"[\u3400-\u9fff\U00020000-\U000323af]")
SUPPLEMENTAL_NAMES = Path(__file__).with_name("machine-names-zh_CN.lang")


class UnrecoverableNbt(ValueError):
    """旧版文本导出缺少二进制标记或含有歧义，无法建立精确身份。"""


def modified_utf8(value):
    encoded = bytearray()
    utf16 = value.encode("utf-16-be", "surrogatepass")
    for (unit,) in struct.iter_unpack(">H", utf16):
        if 0 < unit <= 127:
            encoded.append(unit)
        elif unit <= 2047:
            encoded.extend((0xC0 | unit >> 6, 0x80 | unit & 0x3F))
        else:
            encoded.extend((0xE0 | unit >> 12, 0x80 | unit >> 6 & 0x3F, 0x80 | unit & 0x3F))
    if len(encoded) > 65535:
        raise UnrecoverableNbt("NBT 字符串太长")
    return struct.pack(">H", len(encoded)) + encoded


class OriginalNbt:
    def __init__(self, value):
        self.text = value
        self.offset = 0

    def skip_spaces(self):
        while self.offset < len(self.text) and self.text[self.offset] in " \r\n\t":
            self.offset += 1

    def take(self, token):
        self.skip_spaces()
        if self.text.startswith(token, self.offset):
            self.offset += len(token)
            return True
        return False

    def require(self, token):
        if not self.take(token):
            raise UnrecoverableNbt("缺少 NBT 分隔符")

    def parse(self, depth=0):
        if depth > 20:
            raise UnrecoverableNbt("NBT 层级超过上限")
        if self.take("{"):
            entries = {}
            while not self.take("}"):
                key = KEY.match(self.text, self.offset)
                if key is None or key.group() in entries:
                    raise UnrecoverableNbt("键缺失、存在歧义或重复")
                self.offset = key.end()
                self.require(":")
                entries[key.group()] = self.parse(depth + 1)
                if self.take("}"):
                    break
                self.require(",")
            return 10, entries
        if self.take("["):
            # 旧 NBTTagList 显示元素序号。没有序号的列表可能是整数数组或已丢类型的列表。
            entries = []
            while not self.take("]"):
                self.require(str(len(entries)))
                self.require(":")
                entries.append(self.parse(depth + 1))
                if self.take("]"):
                    break
                self.require(",")
            if not entries or any(entry[0] != entries[0][0] for entry in entries):
                raise UnrecoverableNbt("列表元素类型不唯一")
            return 9, entries
        if self.take('"'):
            end = self.text.find('"', self.offset)
            if end == -1:
                raise UnrecoverableNbt("NBT 字符串不完整")
            text = self.text[self.offset:end]
            # 1.7.10 的 toString 不保证转义引号或反斜杠，只接受无歧义的字符串。
            if re.search(r'[\\"{}\[\],:\x00-\x1f]', text):
                raise UnrecoverableNbt("NBT 字符串转义有歧义")
            self.offset = end + 1
            return 8, modified_utf8(text)
        token = NUMBER.match(self.text, self.offset)
        if token is None:
            raise UnrecoverableNbt("不支持的 NBT 类型")
        suffix = token.group(1).lower()
        content = token.group()[:-1] if suffix else token.group()
        self.offset = token.end()
        code, form = {"b": (1, "b"), "s": (2, "h"), "": (3, "i"), "l": (4, "q"),
                      "f": (5, "f"), "d": (6, "d")}[suffix]
        try:
            primitive = float(content) if code >= 5 else int(content)
            return code, struct.pack(">" + form, primitive)
        except (OverflowError, ValueError, struct.error) as ex:
            raise UnrecoverableNbt("NBT 数值不合法") from ex


def hash_tag(tag, digest):
    """与 RecipeCapture.writeTag 一致，Compound 键排序、List 按反向实际写入。"""
    type_id, value = tag
    digest.update(bytes((type_id,)))
    if type_id == 10:
        digest.update(struct.pack(">i", len(value)))
        for key, entry in sorted(value.items()):
            digest.update(modified_utf8(key))
            hash_tag(entry, digest)
    elif type_id == 9:
        digest.update(struct.pack(">ii", value[0][0], len(value)))
        for entry in reversed(value):
            hash_tag(entry, digest)
    else:
        # CompressedStreamTools.write 使用无名根 Compound，单个叶节点命名为 v。
        digest.update(b"\x0a\x00\x00" + bytes((type_id,)) + b"\x00\x01v")
        digest.update(value)
        digest.update(b"\x00")


def identity_nbt(value):
    if value is None or value == "":
        return ""
    if not isinstance(value, str) or len(value) > 16384:
        raise UnrecoverableNbt("非文本或过长的 NBT")
    parser = OriginalNbt(value)
    tag = parser.parse()
    parser.skip_spaces()
    if tag[0] != 10 or parser.offset != len(value):
        raise UnrecoverableNbt("缺少完整 NBT Compound")
    digest = hashlib.sha256()
    hash_tag(tag, digest)
    return digest.hexdigest()


def index_icons(directory):
    source = {}
    rejected = 0
    for kind, file in (("item", "icon-map.json"), ("fluid", "fluid-icon-map.json")):
        indexed = json.loads((directory / file).read_text(encoding="utf-8"))
        for key, filename in indexed.items():
            identity, _, nbt = key.partition("#")
            try:
                if kind == "item":
                    registry, meta = identity.rsplit("@", 1)
                    meta = int(meta)
                else:
                    registry, meta = identity, 0
                unique = kind, registry, meta, identity_nbt(nbt)
                if not isinstance(filename, str) or not SAFE_ICON.fullmatch(filename):
                    raise ValueError("图标文件名无效")
            except (UnrecoverableNbt, ValueError):
                rejected += 1
                continue
            # 同一精确身份但来源贴图不一致时，只保留名称增强。
            if unique in source and source[unique] != filename:
                source[unique] = None
            else:
                source.setdefault(unique, filename)
    return source, rejected


def translated_machine_names(paths):
    names = {}
    materials = {}
    for path in (SUPPLEMENTAL_NAMES, *paths):
        if path.is_dir():
            resources = path / "resources"
            sources = sorted((resources if resources.is_dir() else path).glob("*/lang/zh_CN.lang"))
            material_source = path / "GregTech.lang"
            if material_source.is_file():
                sources.insert(0, material_source)
        else:
            sources = [path]
        for source in sources:
            with source.open(encoding="utf-8-sig") as translations:
                for line in translations:
                    key, separator, value = line.strip().partition("=")
                    if not separator:
                        continue
                    # GregTech.lang 使用 Forge 的 S: 前缀，资源包的 .lang 直接使用翻译键。
                    key = key.removeprefix("S:")
                    value = re.sub(r"§[0-9A-FK-ORa-fk-or]", "", value).strip()
                    if key == "Material.flerovium_gt5u" and value == "\ue90a":
                        value = "鈇"  # 游戏字体的私用区字符改用网页可显示的标准字。
                    if not CHINESE_TEXT.search(value) or len(value) > 512 or "%" in value:
                        continue
                    if key.startswith("gt.blockmachines.") and key.endswith(".name"):
                        names[key] = value
                    elif key.startswith("Material."):
                        material = key.removeprefix("Material.").lower()
                        materials[material] = value
    for material, name in materials.items():
        names.setdefault(f"gt.blockmachines.gt_frame_{material}.name", f"{name}框架")
    return names


def oracle_rows(path, selected):
    decoder = json.JSONDecoder()
    with path.open("rb") as file, mmap.mmap(file.fileno(), 0, access=mmap.ACCESS_READ) as data:
        # 格式由 Oracle 逐对象输出，资源对象开头固定为 kind 属性。
        # 每次只解码一段有上限的 UTF-8 字节，避免载入 439 MB 原始配方文件。
        for match in RESOURCE_START.finditer(data):
            offset = match.start()
            candidate = data[offset:offset + 16384].decode("utf-8", "ignore")
            try:
                row, _ = decoder.raw_decode(candidate)
                kind = row["kind"]
                registry = row.get("registryId") or (row.get("id") if kind == "fluid" else None)
                if not isinstance(registry, str) or not registry:
                    continue
                key = (kind, registry, int(row.get("meta", 0)), identity_nbt(row.get("nbt")))
            except (KeyError, TypeError, ValueError):
                continue
            if selected is not None and key not in selected:
                continue
            name = row.get("displayName")
            if isinstance(name, str) and 0 < len(name.strip()) <= 512:
                yield key, name.strip()


def convert_icon(source, filename, output):
    from PIL import Image, UnidentifiedImageError
    path = source / filename
    if path.is_symlink() or not path.is_file():
        return None
    try:
        with Image.open(path, formats=("PNG",)) as image:
            if image.width < 1 or image.height < 1 or image.width > 2048 or image.height > 2048:
                return None
            rgba = image.convert("RGBA")
            bbox = rgba.getbbox()
            if not bbox:
                return None
            # 先裁去源渲染图四周大片透明留白，再居中填满 60×60 有效区（四周仅留 2px 安全边距）
            cropped = rgba.crop(bbox)
            inner = ICON_SIZE - ICON_PADDING * 2
            scale = min(inner / cropped.width, inner / cropped.height)
            target_w = max(1, round(cropped.width * scale))
            target_h = max(1, round(cropped.height * scale))
            resample = Image.Resampling.LANCZOS if scale < 1 else Image.Resampling.NEAREST
            fitted = cropped.resize((target_w, target_h), resample)
            canvas = Image.new("RGBA", (ICON_SIZE, ICON_SIZE))
            canvas.paste(fitted, ((ICON_SIZE - target_w) // 2, (ICON_SIZE - target_h) // 2))
            result = io.BytesIO()
            canvas.save(result, "PNG", optimize=True)
    except (OSError, UnidentifiedImageError, Image.DecompressionBombError):
        return None
    data = result.getvalue()
    identity = hashlib.sha256(data).hexdigest()
    target = output / (identity + ".png")
    if not target.exists():
        target.write_bytes(data)
    return identity


def build(oracle, source, output, limit, modernity=None, translations=()):
    output = output.absolute()
    if output.exists():
        raise ValueError("输出路径必须是尚未创建的目录")
    with oracle.open(encoding="utf-8") as file:
        header = file.read(8192)
    if '"format":"dev.gtnhplanner.oracle.v1"' not in header or '"minecraftVersion":"1.7.10"' not in header:
        raise ValueError("需要 Minecraft 1.7.10 的 Oracle v1 导出")
    export_at = re.search(r'"generatedAt"\s*:\s*"([^"]+)"', header)
    if export_at is None:
        raise ValueError("Oracle 导出缺少生成时间")
    icons, rejected = index_icons(source)
    modern_icons, modern_rejected = index_icons(modernity) if modernity else ({}, 0)
    local_names = translated_machine_names(translations)
    names = {}
    resources = set(islice(dict.fromkeys(chain(icons, modern_icons)), limit)) if limit else set(icons).union(modern_icons)
    for identity, name in oracle_rows(oracle, resources if limit else None):
        if identity in names and names[identity] != name:
            names[identity] = None
        else:
            names.setdefault(identity, name)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".gtmon-assets-", dir=output.parent) as stage:
        pack = Path(stage) / "pack"
        pngs = pack / "icons"
        pngs.mkdir(parents=True)
        converted = {}
        rows = []
        for identity in sorted(resources.union(names)):
            variants = []
            for directory, index in ((source, icons), (modernity, modern_icons)):
                filename = index.get(identity)
                descriptor = directory, filename
                if filename and descriptor not in converted:
                    converted[descriptor] = convert_icon(directory, filename, pngs)
                variants.append(converted.get(descriptor))
            name = names.get(identity)
            if name or any(variants):
                rows.append((*identity, name, *variants))
        # 事务上下文只提交事务。发布目录前关闭索引，避免 Windows 上文件仍被占用。
        with closing(sqlite3.connect(pack / "resources.sqlite")) as index, index:
            index.executescript("""PRAGMA user_version=2;
                CREATE TABLE resources(kind TEXT NOT NULL, registry TEXT NOT NULL, metadata INTEGER NOT NULL,
                nbt TEXT NOT NULL, name TEXT, icon TEXT, modernity_icon TEXT,
                PRIMARY KEY(kind,registry,metadata,nbt)) WITHOUT ROWID;
                CREATE TABLE icons(id TEXT PRIMARY KEY) WITHOUT ROWID;
                CREATE TABLE machine_names(key TEXT PRIMARY KEY, name TEXT NOT NULL) WITHOUT ROWID;""")
            index.executemany("INSERT INTO resources VALUES (?,?,?,?,?,?,?)", rows)
            identities = sorted({value for value in converted.values() if value})
            index.executemany("INSERT INTO icons VALUES (?)", [(value,) for value in identities])
            index.executemany("INSERT INTO machine_names VALUES (?,?)", sorted(local_names.items()))
        manifest = {
            "version": 2, "minecraft": "1.7.10", "gtnh": PACK_VERSION, "generatedAt": export_at.group(1),
            "source": oracle.name, "resources": len(rows), "icons": len(identities),
            "modernityResources": sum(row[6] is not None for row in rows), "machineNames": len(local_names),
            "missingIcons": sum(value is None for value in converted.values()),
            "unrecoverableNbt": rejected + modern_rejected,
            "sample": bool(limit),
        }
        (pack / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False) + "\n", encoding="utf-8")
        pack.rename(output)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--oracle", type=Path, required=True)
    parser.add_argument("--icons", type=Path, required=True)
    parser.add_argument("--modernity-icons", type=Path, help="Modernity 的同版本渲染导出")
    parser.add_argument("--translations", type=Path, action="append", default=[],
                        help="提供简体中文的 .lang 文件或 translation-of-gtnh 项目目录")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--limit", type=int, default=0, help="生成只含指定数量资源的冒烟样包")
    options = parser.parse_args()
    if options.limit < 0:
        parser.error("--limit 不能为负数")
    try:
        result = build(options.oracle, options.icons, options.out, options.limit, options.modernity_icons,
                       options.translations)
    except (ValueError, OSError, ImportError, sqlite3.Error) as ex:
        parser.exit(1, f"显示包生成失败：{ex}\n")
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
