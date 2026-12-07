#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$PROJECT_DIR"

rm -rf build/tests
mkdir -p build/tests

javac -d build/tests \
  src/main/java/com/example/ps2chdtool/LogProgress.java \
  src/main/java/com/example/ps2chdtool/OplCrc32.java \
  src/main/java/com/example/ps2chdtool/Transfer.java \
  tests/LogProgressTest.java \
  tests/OplCrc32Test.java \
  tests/TransferTest.java

java -cp build/tests com.example.ps2chdtool.LogProgressTest
java -cp build/tests com.example.ps2chdtool.OplCrc32Test
java -cp build/tests com.example.ps2chdtool.TransferTest
