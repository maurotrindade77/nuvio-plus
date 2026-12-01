#!/usr/bin/env python3
"""Supply and verify the public login settings for the Android CI APKs."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import zipfile

REFERENCE_SHA256 = "31f0acb7b8e368c31750331383ed1bf4cd23aafb4234a43b98a7f6ea12b42231"
API = "https://api.nuvio.tv"
QR = "https://nuvio.tv/tv-login"
TOKEN_PATTERN = rb"(?<=\x00)eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+(?=\x00)"


def native_libraries(apk):
    with zipfile.ZipFile(apk) as archive:
        libraries = sorted(name for name in archive.namelist()
                           if re.fullmatch(r"lib/[^/]+/libmain\.so", name))
        if not libraries:
            raise ValueError(f"{apk.name}: libmain.so ausente")
        for name in libraries:
            yield name, archive.read(name)


def reference_settings(apk):
    if hashlib.sha256(apk.read_bytes()).hexdigest() != REFERENCE_SHA256:
        raise ValueError("O APK de referência precisa ser o Lite ARM64 oficial 2.0.8 (SHA-256 diferente).")
    _, library = next(native_libraries(apk))
    if any(value.encode() + b"\0" not in library for value in (API, QR)):
        raise ValueError("Os endereços esperados do login não estão no APK de referência.")

    keys = set()
    for token in re.findall(TOKEN_PATTERN, library):
        payload = token.split(b".")[1]
        claims = json.loads(base64.urlsafe_b64decode(payload + b"=" * (-len(payload) % 4)))
        if claims.get("iss") == "supabase" and claims.get("role") == "anon":
            keys.add(token.decode("ascii"))
    if len(keys) != 1:
        raise ValueError("O APK de referência precisa conter uma única chave pública anon do Supabase.")
    return {
        "NUVIO_SUPABASE_URL": API,
        "NUVIO_SUPABASE_ANON_KEY": keys.pop(),
        "TV_LOGIN_WEB_BASE_URL": QR,
    }


def verify(apk, values):
    for name, library in native_libraries(apk):
        if any(value.encode() + b"\0" not in library for value in values):
            raise ValueError(f"{apk.name}: configuração de login incompleta em {name}")
        print(f"{apk.name}: login configurado em {name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path, help="APK Lite ARM64 oficial 2.0.8")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--properties", type=Path, help="cria um arquivo de configuração para o build")
    mode.add_argument("--verify", type=Path, nargs="+", help="confere os APKs antes da publicação")
    args = parser.parse_args()
    try:
        settings = reference_settings(args.reference)
        if args.properties:
            fd = os.open(args.properties, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "w", encoding="ascii") as out:
                for name, value in settings.items():
                    out.write(f"{name}={value}\n")
            print("Configuração pública de login gerada a partir do APK oficial.")
        else:
            for apk in args.verify:
                verify(apk, settings.values())
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
