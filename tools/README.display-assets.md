# 生成监控显示资源包

准备 GTNH 2.9.2 的中文 Oracle v1 导出和同一次导出的渲染图标目录。该目录包含 `icon-map.json`、`fluid-icon-map.json` 和 PNG。生成器需要 Python 3.10+ 和 Pillow 12.2.0。

在独立 Python 环境中执行 `python3 -m pip install -r tools/requirements-display.txt` 安装指定依赖。生成器和测试使用同一个环境。

~~~bash
python3 tools/build_display_assets.py \
  --oracle /path/to/gtnh-oracle.json \
  --icons /path/to/GTNH-Calc-Oracle-Rendered-Icons \
  --out /path/to/new-monitor-assets
~~~

`--out` 指向新目录。`--limit 64` 可生成用于本地冒烟测试的小样包。输出包括来源清单、只读 SQLite 索引和 64×64 PNG。将 `assets.path` 指向输出目录，再执行 `/gtmon reload`。

注册名保留大小写和 metadata。普通条目与带 NBT 的条目分别查找。旧导出的字节数组、丢失类型的列表和转义不明确的字符串无法精确还原，生成器跳过这些变体，网页继续使用服务端原始名称。清单记录无法匹配的变体和缺失图标数量。Oracle 清单所含版本信息有限，`gtnh` 字段记录资源包适配的目标版本，实时配方内容仍由服务端提供。

~~~bash
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tools -p test_display_assets.py
~~~
