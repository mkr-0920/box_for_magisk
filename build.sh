#!/bin/sh

set -eu
version=$(sed -n 's/^version=//p' module.prop | tr -d '\r')
archive="box_for_root-${version:?missing module version}.zip"
test -s box/tools/box-manager.dex && test -s box/tools/ctwap-dns.dex || {
  echo "Missing Android backend. See tools/box-manager and tools/ctwap-dns." >&2
  exit 1
}

# Normalize scripts from Windows checkouts, but never run newline conversion on DEX.
zip -r -o -X -ll "$archive" META-INF box webroot action.sh box_service.sh customize.sh module.prop sbfr uninstall.sh LICENSE README.md -x 'box/tools/*.dex'
zip -o -X "$archive" box/tools/*.dex
