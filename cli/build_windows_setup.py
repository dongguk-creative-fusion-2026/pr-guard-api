"""Build the local per-user MSI with Windows CPython 3.12 (msilib)."""
import argparse
import hashlib
import json
import msilib as m
from msilib import schema, sequence
from pathlib import Path
import tempfile
from uuid import NAMESPACE_URL, uuid5
from zipfile import ZipFile

from build_skill import build
from prguard import checked_url


def guid(name):
    return "{" + str(uuid5(NAMESPACE_URL, "https://prguard.local/installer/" + name)).upper() + "}"


def write_msi(output, payload, skill):
    db = m.init_database(str(output), schema, "PR Guard for Codex", guid("desktop/0.2.0"), "0.2.0", "PR Guard")
    cab = m.CAB("Desktop")
    feature = m.Feature(db, "Desktop", "PR Guard", "Desktop CLI and Codex Skill", 1)
    feature.set_current()
    root = m.Directory(db, cab, None, str(payload), "TARGETDIR", "SourceDir")
    local = m.Directory(db, cab, root, "", "LocalAppDataFolder", ".")
    app = m.Directory(db, cab, local, "", "Guard", "PRGuard")
    cli = m.Directory(db, cab, app, "", "CliDir", "Desktop")
    codex = m.Directory(db, cab, root, "", "CODEXROOT", ".")
    skills = m.Directory(db, cab, codex, "", "SkillsDir", "skills")
    dest = m.Directory(db, cab, skills, "", "SkillDir", "prguard")
    scripts = m.Directory(db, cab, dest, "", "SkillScriptsDir", "scripts")
    for directory, paths in [(cli, sorted(payload.iterdir())), (dest, [skill]),
                             (scripts, [skill.parent / "scripts" / "agent.ps1"])]:
        for file in paths:
            ident = m.make_id(directory.logical + "_" + file.name)
            directory.start_component(ident, feature, flags=0, keyfile=file.name, uuid=guid(ident))
            directory.add_file(file.name, src=str(file))
    m.add_data(db, "CustomAction", [
        ("DefaultCodex", 51, "CODEXROOT", "[%USERPROFILE]\\.codex"),
        ("CustomCodex", 51, "CODEXROOT", "[%CODEX_HOME]"),
    ])
    locations = [("DefaultCodex", "NOT CODEXROOT", 750), ("CustomCodex", "NOT Installed AND %CODEX_HOME", 751)]
    m.add_data(db, "InstallExecuteSequence", sequence.InstallExecuteSequence + locations)
    ui = [row for row in sequence.InstallUISequence if row[0] not in {"ExitDialog", "FatalError", "UserExit"}]
    m.add_data(db, "InstallUISequence", ui + locations + [("Welcome", "NOT Installed", 1100), ("Finished", None, -1)])
    welcome = m.Dialog(db, "Welcome", 50, 50, 285, 95, 3, "PR Guard for Codex", "Install", "Install", "Cancel")
    welcome.text("Message", 12, 12, 258, 36, 3, "Install the PR Guard CLI and Skill for your Windows account.")
    welcome.pushbutton("Install", 130, 62, 65, 18, 3, "Install", "Cancel").event("EndDialog", "Return")
    welcome.pushbutton("Cancel", 200, 62, 65, 18, 3, "Cancel", "Install").event("EndDialog", "Exit")
    finish = m.Dialog(db, "Finished", 50, 50, 285, 95, 3, "PR Guard for Codex", "Close", "Close", "Close")
    finish.text("Message", 12, 12, 260, 40, 3, "Setup finished. Open a new Codex chat and paste your sandbox pull request link.")
    finish.pushbutton("Close", 200, 62, 65, 18, 3, "Close", None).event("EndDialog", "Return")
    cab.commit(db)
    db.Commit()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--api-origin", default="http://localhost:8080")
    args = parser.parse_args()
    url = checked_url(args.api_origin)
    if url.path not in {"", "/"} or url.fragment or url.query:
        parser.error("--api-origin must be an origin")
    args.output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        build(argparse.Namespace(target="windows/amd64", output=work, download_url=None), work)
        bundle = work / "skill" / "prguard"
        archive = bundle / "assets" / "cli.zip"
        if hashlib.sha256(archive.read_bytes()).hexdigest() != json.loads((bundle / "manifest.json").read_text())["sha256"]:
            raise ValueError("CLI checksum mismatch")
        desktop = work / "desktop"
        with ZipFile(archive) as zip_file:
            zip_file.extractall(desktop)
        (desktop / "api-origin.txt").write_text(args.api_origin.rstrip("/"), encoding="utf8")
        write_msi(args.output / "PRGuard-Codex-Setup.msi", desktop, bundle / "SKILL.md")
