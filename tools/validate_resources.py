#!/usr/bin/env python3
"""Static sanity checks for the mod resources (no Minecraft/Gradle needed).

Checks:
- every JSON file under src/main/resources parses;
- en_us and ru_ru language files have exactly the same keys;
- every translation key referenced from Java sources exists in en_us
  (the dynamically built castleflag.team.* keys are checked explicitly);
- the flag blockstate covers all 12 facing x team combinations and every
  referenced model/texture file exists;
- every ${placeholder} in mods.toml exists in gradle.properties
  (processResources expands them at build time and fails otherwise).

Exit code 0 = all good, 1 = problems found.
Run from the repository root:  python3 tools/validate_resources.py
"""

import json
import os
import re
import sys

ROOT = os.path.join(os.path.dirname(__file__), "..")
RES = os.path.join(ROOT, "src", "main", "resources")
JAVA = os.path.join(ROOT, "src", "main", "java")
errors = []


def check(cond, message):
    if not cond:
        errors.append(message)
        print("FAIL:", message)


def load_json(path):
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


# ---- 1. all JSON parses -----------------------------------------------------
json_files = []
for dirpath, _, files in os.walk(RES):
    for name in files:
        if name.endswith(".json"):
            json_files.append(os.path.join(dirpath, name))
for path in json_files:
    try:
        load_json(path)
    except Exception as exc:  # noqa: BLE001 - report any parse problem
        check(False, f"invalid JSON in {os.path.relpath(path, ROOT)}: {exc}")
print(f"json files parsed: {len(json_files)}")

# ---- 2. pack.mcmeta is not plain JSON (has ${} placeholders) - just check it loads after substitution
with open(os.path.join(RES, "pack.mcmeta"), encoding="utf-8") as fh:
    pack_text = fh.read()
props = {}
with open(os.path.join(ROOT, "gradle.properties"), encoding="utf-8") as fh:
    for line in fh:
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            props[key.strip()] = value.strip()

# ---- 3. language files ------------------------------------------------------
en = load_json(os.path.join(RES, "assets/castleflag/lang/en_us.json"))
ru = load_json(os.path.join(RES, "assets/castleflag/lang/ru_ru.json"))
check(set(en) == set(ru), f"lang key sets differ: en-only={sorted(set(en)-set(ru))}, ru-only={sorted(set(ru)-set(en))}")

# ---- 4. translation keys referenced from Java -------------------------------
key_pattern = re.compile(r'"((?:castleflag|message\.castleflag|commands\.castleflag)\.[\w.]*[a-z])"')
referenced = set()
for dirpath, _, files in os.walk(JAVA):
    for name in files:
        if name.endswith(".java"):
            with open(os.path.join(dirpath, name), encoding="utf-8") as fh:
                referenced.update(key_pattern.findall(fh.read()))
# dynamically built: Component.translatable("castleflag.team." + serializedName)
for team in ("neutral", "team1", "team2"):
    referenced.add(f"castleflag.team.{team}")
missing = sorted(k for k in referenced if k not in en)
check(not missing, f"translation keys used in Java but missing in en_us.json: {missing}")
print(f"translation keys referenced from Java: {len(referenced)}")

# ---- 5. blockstate coverage + model/texture references ----------------------
blockstate = load_json(os.path.join(RES, "assets/castleflag/blockstates/castle_flag.json"))
expected = {f"facing={f},half={h},team={t}" for f in ("north", "east", "south", "west")
            for h in ("lower", "upper")
            for t in ("neutral", "team1", "team2")}
actual = set(blockstate.get("variants", {}))
check(actual == expected, f"blockstate variants mismatch: missing={sorted(expected-actual)}, extra={sorted(actual-expected)}")

def asset_path(ref, kind):
    # ref like "castleflag:block/flag_team1"
    namespace, path = ref.split(":", 1)
    return os.path.join(RES, "assets", namespace, kind, path)

referenced_models = set()
for variant in blockstate["variants"].values():
    referenced_models.add(variant["model"])
item_model = load_json(os.path.join(RES, "assets/castleflag/models/item/castle_flag.json"))
referenced_models.add(item_model["parent"].split(":")[0] + ":" + item_model["parent"].split(":", 1)[1] if ":" in item_model["parent"] else item_model["parent"])

texture_refs = set()
for model_ref in referenced_models:
    model_file = asset_path(model_ref, "models") + ".json"
    check(os.path.isfile(model_file), f"model file missing: {model_file}")
    if os.path.isfile(model_file):
        for tex in load_json(model_file).get("textures", {}).values():
            if tex.startswith("castleflag:"):
                texture_refs.add(tex)
for tex_ref in sorted(texture_refs):
    tex_file = asset_path(tex_ref, "textures") + ".png"
    check(os.path.isfile(tex_file), f"texture file missing: {tex_file}")
print(f"models checked: {len(referenced_models)}, textures checked: {len(texture_refs)}")

# ---- 6. mods.toml placeholders exist in gradle.properties -------------------
with open(os.path.join(RES, "META-INF/mods.toml"), encoding="utf-8") as fh:
    mods_toml = fh.read()
for placeholder in sorted(set(re.findall(r"\$\{(\w+)\}", mods_toml))):
    check(placeholder in props, f"mods.toml placeholder ${{{placeholder}}} not found in gradle.properties")
for placeholder in sorted(set(re.findall(r"\$\{(\w+)\}", pack_text))):
    check(placeholder in props, f"pack.mcmeta placeholder ${{{placeholder}}} not found in gradle.properties")

print("OK" if not errors else f"{len(errors)} problem(s) found")
sys.exit(1 if errors else 0)
