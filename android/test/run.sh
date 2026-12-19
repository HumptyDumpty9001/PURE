#!/usr/bin/env bash
# Tests the scraper of the Android app on a computer (JDK and git needed; org.json comes from GitHub).
set -euo pipefail
cd "$(dirname "$0")/.."
T="$(mktemp -d)"
git clone -q --depth 1 https://github.com/stleary/JSON-java "$T/json"
mkdir -p "$T/gen/io/github/purealarm" "$T/classes"
printf 'package io.github.purealarm;\nfinal class Config { static final String VERSION = "test"; }\n' > "$T/gen/io/github/purealarm/Config.java"
javac -encoding UTF-8 -nowarn -d "$T/classes" $(find "$T/json/src/main/java" -name '*.java') \
  src/io/github/purealarm/Scraper.java "$T/gen/io/github/purealarm/Config.java" test/io/github/purealarm/ScraperTest.java
java -Dfixtures=../tests/fixtures -cp "$T/classes" io.github.purealarm.ScraperTest
