from contextlib import closing
import hashlib
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

from build_display_assets import UnrecoverableNbt, build, convert_icon, identity_nbt


class DisplayAssetTest(unittest.TestCase):
    def test_canonical_nbt_uses_runtime_encoding(self):
        # Compound 下单个 byte 叶节点 mode，采用 RecipeCapture 的 DataOutput 写入顺序。
        expected = bytes.fromhex("0a0000000100046d6f6465010a0000010001760100")
        self.assertEqual(hashlib.sha256(expected).hexdigest(), identity_nbt("{mode:1b}"))
        self.assertNotEqual(identity_nbt("{mode:1b}"), identity_nbt("{mode:1s}"))
        self.assertEqual(identity_nbt("{z:1,mode:1b}"), identity_nbt("{mode:1b,z:1}"))
        self.assertNotEqual(identity_nbt("{a:[0:1b,1:2b]}"), identity_nbt("{a:[0:2b,1:1b]}"))
        for ambiguous in ("{a:[3 bytes]}", "{a:[]}", "{a:[1,2]}", "{a:1,a:2}", "{name:\"a\\\"b\"}"):
            with self.assertRaises(UnrecoverableNbt):
                identity_nbt(ambiguous)

    def test_export_preserves_case_metadata_and_uses_separate_exact_variants(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as workspace:
            root = Path(workspace)
            source = root / "icons"
            source.mkdir()
            Image.new("RGBA", (32, 32), "#446688").save(source / "fixture.png")
            index = {
                "GregTech:machine@3#": "fixture.png",
                "GregTech:machine@3#{mode:1b}": "fixture.png",
                "GregTech:machine@3#{mode:[1 bytes]}": "fixture.png",
                "gregtech:machine@3#": "outside.png",
            }
            (source / "icon-map.json").write_text(json.dumps(index), encoding="utf-8")
            (source / "fluid-icon-map.json").write_text("{}", encoding="utf-8")
            modernity = root / "modernity"
            modernity.mkdir()
            Image.new("RGBA", (32, 32), "#774488").save(modernity / "fixture.png")
            (modernity / "icon-map.json").write_text('{"GregTech:machine@3#":"fixture.png"}', encoding="utf-8")
            (modernity / "fluid-icon-map.json").write_text("{}", encoding="utf-8")
            lang = root / "zh_CN.lang"
            lang.write_text("gt.blockmachines.example.name=§a原型机器\n"
                            "gt.blockmachines.example.name=Untranslated\n"
                            "    S:Material.iron=铁\n"
                            "    S:Material.flerovium_gt5u=\ue90a\n", encoding="utf-8")
            oracle = root / "oracle.json"
            oracle.write_text(json.dumps({
                "format": "dev.gtnhplanner.oracle.v1", "minecraftVersion": "1.7.10",
                "generatedAt": "2026-12-08T01:30:28Z", "entries": [
                    {"kind": "item", "registryId": "GregTech:machine", "meta": 3, "displayName": "原型机器"},
                    {"kind": "item", "registryId": "GregTech:machine", "meta": 3,
                     "nbt": "{mode:1b}", "displayName": "指定模式"},
                    {"kind": "item", "registryId": "gregtech:machine", "meta": 3, "displayName": "小写注册项"},
                ],
            }, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
            target = root / "output"
            manifest = build(oracle, source, target, 0, modernity, [lang])
            self.assertEqual(3, manifest["resources"])
            self.assertEqual(1, manifest["unrecoverableNbt"])
            self.assertEqual(1, manifest["missingIcons"])
            self.assertEqual(1, manifest["modernityResources"])
            with closing(sqlite3.connect(target / "resources.sqlite")) as connection:
                query = "SELECT registry,metadata,nbt,name,icon,modernity_icon FROM resources ORDER BY registry,nbt"
                found = connection.execute(query).fetchall()
                keys = ("gt.blockmachines.example.name", "gt.blockmachines.gt_frame_iron.name",
                        "gt.blockmachines.gt_frame_flerovium_gt5u.name")
                translations = connection.execute("SELECT key,name FROM machine_names WHERE key IN (?,?,?)", keys)
                self.assertEqual(dict(zip(keys, ("原型机器", "铁框架", "鈇框架"))), dict(translations))
            self.assertEqual(("GregTech:machine", 3, "", "原型机器"), found[0][:4])
            self.assertEqual(("GregTech:machine", 3, identity_nbt("{mode:1b}"), "指定模式"), found[1][:4])
            self.assertEqual(("gregtech:machine", 3, "", "小写注册项", None, None), found[2])
            self.assertIsNone(found[1][5])
            self.assertNotEqual(found[0][4], found[0][5])
            with Image.open(target / "icons" / (found[0][4] + ".png")) as icon:
                self.assertEqual((64, 64), icon.size)

    def test_convert_icon_trims_transparent_margins_and_maximizes_subject(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as workspace:
            root = Path(workspace)
            source = root / "src"
            output = root / "out"
            source.mkdir()
            output.mkdir()
            # 模拟 Oracle 256×256 渲染图：仅中心 114×126 为机器实体，周围存在大片透明空白
            padded = Image.new("RGBA", (256, 256), (0, 0, 0, 0))
            padded.paste((68, 120, 180, 255), (71, 65, 185, 191))
            padded.save(source / "machine.png")
            identity = convert_icon(source, "machine.png", output)
            self.assertIsNotNone(identity)
            with Image.open(output / f"{identity}.png") as icon:
                self.assertEqual((64, 64), icon.size)
                bbox = icon.getbbox()
                self.assertIsNotNone(bbox)
                bw = bbox[2] - bbox[0]
                bh = bbox[3] - bbox[1]
                self.assertGreaterEqual(bh, 58)
                self.assertGreaterEqual(bw, 52)


if __name__ == "__main__":
    unittest.main()
