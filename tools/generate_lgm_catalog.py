#!/usr/bin/env python3
"""
Converts Stormux linux-game-manager (.launch/*.sh, .install/*.sh, .launch/*.game,
.includes/ipfs.sh, .includes/wickets.sh) into a structured JSON catalog bundled
into VoxDeck at app/src/main/assets/voxdeck/lgm-catalog.json.
"""

from __future__ import annotations

import json
import os
import re
import sys
from pathlib import Path

DEFAULT_IPFS_GATEWAY = "https://ipfs.stormux.org"

WEB_GAME_DESCRIPTIONS = {
    "Aliens": "Classic browser-based arcade audio shooter by Jamie Teh (NVDA co-founder). Playable immediately with keyboard and WebAudio.",
    "Battle Weary": "Accessible browser-based turn-based RPG hosted on itch.io.",
    "Cacophony": "Accessible browser audio game hosted on itch.io.",
    "Echo Commander": "Accessible browser-based audio strategy and command game.",
    "Oriol Gomez Minigames": "Collection of accessible browser minigames by Oriol Gomez.",
    "QuentinC Play Room": "Accessible online multiplayer card, board, and dice game platform.",
    "Trigaea": "Accessible browser-based exploration and adventure game hosted on itch.io.",
}

MOD_GAME_MAP = {
    "Slay the Spire": ("646570", "Play via Steam + Phase 4 Accessibility Mods (ModTheSpire + BaseMod + Say the Spire)."),
    "Stardew Valley": ("413150", "Play via Steam + Phase 4 Accessibility Mods (SMAPI + Stardew Access)."),
}


def slugify(name: str) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")
    return slug or "game"


def norm_title(name: str) -> str:
    return re.sub(r"[^a-z0-9]+", "", name.lower())


def is_disabled(script: str) -> bool:
    first = script.lstrip("\ufeff").splitlines()
    return bool(first and first[0].startswith("#//"))


def parse_ipfs_map(lgm_root: Path) -> dict[str, str]:
    ipfs_file = lgm_root / ".includes" / "ipfs.sh"
    if not ipfs_file.is_file():
        return {}
    text = ipfs_file.read_text(encoding="utf-8", errors="replace")
    mapping: dict[str, str] = {}
    for m in re.finditer(r'\[([^\]]+)\]="([^"]+)"', text):
        key = m.group(1).strip()
        val = m.group(2).replace("${ipfsGateway}", DEFAULT_IPFS_GATEWAY)
        mapping[key] = val
    return mapping


def load_agm_index(agm_json: Path) -> dict[str, str]:
    if not agm_json.is_file():
        return {}
    data = json.loads(agm_json.read_text(encoding="utf-8"))
    return {norm_title(g["name"]): g["id"] for g in data.get("games", [])}


def extract_launch_summary(lgm_root: Path, name: str) -> str:
    launch_file = lgm_root / ".launch" / f"{name}.game"
    if not launch_file.is_file():
        return ""
    text = launch_file.read_text(encoding="utf-8", errors="replace")
    for line in text.splitlines():
        s = line.strip()
        if not s or s.startswith("#") or s.startswith("pushd") or s.startswith("cd ") or s.startswith("check_"):
            continue
        if "${installPath}" in s or "./" in s or "AppImage" in s or ".py" in s or ".tin" in s:
            return s[:180]
    return ""


def parse_web_game(path: Path) -> dict | None:
    name = path.stem
    if name.lower() == "donate":
        return None
    text = path.read_text(encoding="utf-8", errors="replace")
    if is_disabled(text):
        return None
    m = re.search(r'open_url\s+"([^"]+)"|open_url\s+\'([^\']+)\'|(https?://\S+)', text)
    if not m:
        return None
    url = m.group(1) or m.group(2) or m.group(3)
    return {
        "id": slugify(name),
        "name": name,
        "runtimeKind": "WEB",
        "arch": ["any"],
        "webUrl": url,
        "downloadUrls": [],
        "githubRepo": "",
        "githubTag": "",
        "githubAssetRegex": "",
        "storeUrl": url,
        "steamAppId": "",
        "agmEquivalentId": "",
        "usesSpeechDispatcher": False,
        "launchHint": url,
        "description": WEB_GAME_DESCRIPTIONS.get(
            name,
            f"Browser-based accessible game from Stormux Linux Game Manager ({url}).",
        ),
    }


def parse_install_game(
    path: Path,
    lgm_root: Path,
    ipfs_map: dict[str, str],
    agm_index: dict[str, str],
) -> dict | None:
    name = path.stem
    text = path.read_text(encoding="utf-8", errors="replace")
    if is_disabled(text):
        return None

    agm_equiv = agm_index.get(norm_title(name), "")
    launch_hint = extract_launch_summary(lgm_root, name)
    lower = text.lower()

    # 1. PC store + accessibility mod titles routed to Phase 4
    if name in MOD_GAME_MAP:
        steam_id, desc = MOD_GAME_MAP[name]
        return {
            "id": slugify(name),
            "name": name,
            "runtimeKind": "ACCESSIBILITY_MOD",
            "arch": ["x86_64", "aarch64"],
            "webUrl": "",
            "downloadUrls": [],
            "githubRepo": "",
            "githubTag": "",
            "githubAssetRegex": "",
            "storeUrl": f"https://store.steampowered.com/app/{steam_id}/",
            "steamAppId": steam_id,
            "agmEquivalentId": agm_equiv,
            "usesSpeechDispatcher": False,
            "launchHint": launch_hint,
            "description": desc,
        }

    # Special case: Wickets uses .includes/wickets.sh
    if name == "Wickets":
        return {
            "id": slugify(name),
            "name": name,
            "runtimeKind": "LINUX_NATIVE_ARCHIVE",
            "arch": ["x86_64"],
            "webUrl": "",
            "downloadUrls": [],
            "githubRepo": "orinks-games/wickets",
            "githubTag": "latest",
            "githubAssetRegex": r"^wickets-.*-linux-x64\.tar\.gz$",
            "storeUrl": "https://github.com/orinks-games/wickets",
            "steamAppId": "",
            "agmEquivalentId": agm_equiv,
            "usesSpeechDispatcher": True,
            "launchHint": "wickets",
            "description": "Accessible cricket audio game by Orinks Games (Linux x86_64 GitHub release).",
        }

    # Special case: Top Speed uses GitHub release-build tag
    if name == "Top Speed":
        return {
            "id": slugify(name),
            "name": name,
            "runtimeKind": "LINUX_NATIVE_ARCHIVE",
            "arch": ["x86_64"],
            "webUrl": "",
            "downloadUrls": [],
            "githubRepo": "diamondStar35/top_speed",
            "githubTag": "release-build",
            "githubAssetRegex": r"^TopSpeed-linux-x64-Release-v-.*\.zip$",
            "storeUrl": "https://github.com/diamondStar35/top_speed",
            "steamAppId": "",
            "agmEquivalentId": agm_equiv,
            "usesSpeechDispatcher": True,
            "launchHint": "TopSpeed",
            "description": "Open-source cross-platform Top Speed racing audio game (Linux x86_64 GitHub release).",
        }

    # Collect architecture support
    arches: list[str] = []
    if "aarch64" in lower or "arm64" in lower:
        arches.append("aarch64")
    if "x86_64" in lower or "x64" in lower or "linux64" in lower:
        arches.append("x86_64")
    if not arches:
        arches = ["any"]

    # Resolve IPFS URLs (prefer aarch64 for Android devices, keep x86_64 secondary)
    download_urls: list[str] = []
    for m in re.finditer(r'ipfs\[([^\]]+)\]', text):
        raw_key = m.group(1)
        if "$(uname -m)" in raw_key:
            for arch in ("aarch64", "x86_64"):
                resolved_key = raw_key.replace("$(uname -m)", arch)
                if resolved_key in ipfs_map:
                    url = ipfs_map[resolved_key]
                    if url not in download_urls:
                        download_urls.append(url)
        elif raw_key in ipfs_map:
            url = ipfs_map[raw_key]
            if url not in download_urls:
                download_urls.append(url)

    # Resolve direct URLs with $(uname -m) expansion
    for m in re.finditer(r'https?://(?:\$\(uname -m\)|[^\s"\'<>)$]|\$)+', text):
        raw = m.group(0).rstrip(";")
        if "${version}" in raw or "${smapiVersion}" in raw or "${" in raw:
            continue
        if "$(uname -m)" in raw:
            for arch in ("aarch64", "x86_64"):
                cand = raw.replace("$(uname -m)", arch)
                if cand not in download_urls:
                    download_urls.append(cand)
        elif raw not in download_urls:
            download_urls.append(raw)

    # Separate direct downloadable archives/AppImages from store/repo URLs
    direct_downloads: list[str] = []
    store_url = ""
    git_repo_url = ""
    for u in download_urls:
        ul = u.lower()
        base = ul.split("?")[0]
        if "/ipfs/" in ul or base.endswith((".appimage", ".zip", ".tar.gz", ".tgz", ".tar.xz", ".7z")):
            direct_downloads.append(u)
        elif "itch.io" in ul:
            store_url = store_url or u
        elif ul.endswith(".git") or "github.com/" in ul or "gitlab.com/" in ul or "git.stormux.org/" in ul or "git.2mb.codes/" in ul:
            git_repo_url = git_repo_url or u
            store_url = store_url or u
        else:
            store_url = store_url or u

    # Classify runtime kind
    uses_spd = any(k in lower for k in ("speechd", "speech-dispatcher", "spd-say", "accessible_output", "espeak"))
    if any(".appimage" in u.lower() for u in direct_downloads) and "aarch64" in arches:
        runtime_kind = "LINUX_APPIMAGE_ARM64"
        desc = f"Native ARM64 Linux AppImage from Stormux LGM ({'IPFS' if any('/ipfs/' in u for u in direct_downloads) else 'GitHub'})."
    elif "tt++" in lower or "tintin" in lower:
        runtime_kind = "MUD_TINTIN"
        desc = "TinTin++ accessible MUD soundpack and client profile."
    elif "itch.io" in store_url.lower():
        runtime_kind = "ITCH_LINUX"
        arch_note = "ARM64 & x86_64 Linux" if "aarch64" in arches else "x86_64 Linux"
        desc = f"Linux accessible game distributed on itch.io ({arch_note})."
    elif "python" in lower and not direct_downloads:
        runtime_kind = "LINUX_PYTHON"
        uses_spd = True
        desc = "Open-source Python accessible game using Speech Dispatcher (bridged via EchoDeck's Python speechd shim)."
    elif direct_downloads:
        runtime_kind = "LINUX_NATIVE_ARCHIVE"
        extra = " Windows version also available in Audiogame Manager." if agm_equiv else ""
        desc = f"Direct-download Linux game archive ({', '.join(arches)}).{extra}"
    else:
        runtime_kind = "LINUX_NATIVE_ARCHIVE"
        desc = f"Linux accessible game recipe from Stormux Linux Game Manager ({', '.join(arches)})."

    if name == "RS Games":
        uses_spd = True
        desc = "Accessible multiplayer board and card game client (RS Games v2.3). Windows version also available in Audiogame Manager."
    elif name == "FreeDoom":
        desc = "Toby Accessibility Mod for Doom / FreeDoom (audio cues and spatial navigation)."
    elif name in ("Papa Sangre", "Papa Sangre II", "The Nightjar", "Audio Defence", "Soul Trapper"):
        desc = f"Classic binaural 3D audio survival/adventure game packaged as an ARM64 Linux AppImage."

    return {
        "id": slugify(name),
        "name": name,
        "runtimeKind": runtime_kind,
        "arch": arches,
        "webUrl": "",
        "downloadUrls": direct_downloads,
        "githubRepo": "",
        "githubTag": "",
        "githubAssetRegex": "",
        "storeUrl": store_url or git_repo_url,
        "steamAppId": "",
        "agmEquivalentId": agm_equiv,
        "usesSpeechDispatcher": uses_spd,
        "launchHint": launch_hint,
        "description": desc,
    }


def main() -> int:
    lgm_root = Path(
        sys.argv[1]
        if len(sys.argv) > 1
        else r"C:\Users\Devin Prater\.gemini\antigravity-cli\brain\54bd9ea8-d150-451b-9f03-9c42bdb31db7\scratch\linux-game-manager"
    )
    repo_root = Path(__file__).resolve().parent.parent
    out_path = repo_root / "app" / "src" / "main" / "assets" / "voxdeck" / "lgm-catalog.json"
    agm_path = repo_root / "app" / "src" / "main" / "assets" / "voxdeck" / "agm-catalog.json"

    ipfs_map = parse_ipfs_map(lgm_root)
    agm_index = load_agm_index(agm_path)

    games: list[dict] = []
    seen_ids: set[str] = set()

    for p in sorted((lgm_root / ".launch").glob("*.sh")):
        entry = parse_web_game(p)
        if entry and entry["id"] not in seen_ids:
            seen_ids.add(entry["id"])
            games.append(entry)

    for p in sorted((lgm_root / ".install").glob("*.sh")):
        entry = parse_install_game(p, lgm_root, ipfs_map, agm_index)
        if entry and entry["id"] not in seen_ids:
            seen_ids.add(entry["id"])
            games.append(entry)

    games.sort(key=lambda g: g["name"].lower())

    counts: dict[str, int] = {}
    for g in games:
        counts[g["runtimeKind"]] = counts.get(g["runtimeKind"], 0) + 1

    payload = {
        "schemaVersion": 1,
        "source": "https://git.stormux.org/storm/linux-game-manager",
        "gameCount": len(games),
        "countsByRuntime": counts,
        "games": games,
    }

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Wrote {len(games)} games to {out_path}")
    print("Breakdown:", json.dumps(counts, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
