#!/bin/bash
# Push sticker-maker to GitHub (repo hozin-king/sticker-maker).
# Repo must already exist on GitHub (created via the signed-in hozin-king
# browser session). First push needs GitHub auth — use the browser
# session / credential flow, do NOT paste a token into this file.
# Usage: ./push.sh
set -e
cd "$(dirname "$0")"
git init -b main 2>/dev/null || git init
git add -A
git commit -m "Sticker Maker: clean WhatsApp sticker pack maker + GitHub Actions build" || echo "nothing new to commit"
git remote remove origin 2>/dev/null || true
git remote add origin https://github.com/hozin-king/sticker-maker.git
git push -u origin main
