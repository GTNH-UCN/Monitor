# 生成监控显示资源包

准备 GTNH 2.9.2 的中文 Oracle v1 导出，以及原版和 Modernity 各自的渲染图标目录。每个图标目录包含 `icon-map.json`、`fluid-icon-map.json` 和 PNG。可另外提供中文翻译项目目录。生成器用已注册的翻译键补充机器名称，从 `GregTech.lang` 的材料名生成各材料框架名称，并为少量未译型号提供按翻译键匹配的补充译名。

生成器需要 Python 3.10+ 和 Pillow 12.2.0。在独立 Python 环境中通过 `python3 -m pip install -r tools/requirements-display.txt` 安装，生成器和测试使用同一个环境。

~~~bash
python3 tools/build_display_assets.py \
  --oracle /path/to/Original_ZH/GTNH-Calc-Oracle/gtnh-oracle.json \
  --icons /path/to/Original_ZH/GTNH-Calc-Oracle-Rendered-Icons \
  --modernity-icons /path/to/Original_ZH_Texture/GTNH-Calc-Oracle-Rendered-Icons \
  --translations /path/to/translation-of-gtnh \
  --out /path/to/new-monitor-assets
~~~

`--out` 指向新目录。`--limit 64` 可生成用于本地冒烟测试的小样包。`--modernity-icons` 可省略来构建只含原版的资源包。输出包括来源清单、只读 SQLite 索引和 64×64 PNG。将该目录放到监控数据目录的 `assets/`，或将 `assets.path` 设置为该目录，再执行 `/gtmon reload`。旧版单图标资源包也可继续读取。

网页设置可以切换原版和 Modernity。浏览器只请求当前显示的图标，成功返回的图标按内容散列命名并缓存一年。更新图片会生成新的 URL。资源目录独立于 MOD JAR，可随源数据更新。

注册名保留大小写和 metadata，带 NBT 的条目按完整身份查找。无法精确还原的旧文本 NBT 跳过该变体。缺少某套图标时使用另一套可用图标，缺少译名时保留服务端名称。清单记录无法匹配的变体和缺失图标数量。

~~~bash
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tools -p test_display_assets.py
~~~
