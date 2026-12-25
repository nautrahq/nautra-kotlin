#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Builds the test image: one static arm64 program in an uncompressed tar.
set -e; cd "$(dirname "$0")/probe"; T=$(mktemp -d); mkdir -p $T/bin $T/etc $T/tmp $T/data
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GO111MODULE=off go build -trimpath -ldflags='-s -w' -o $T/bin/probe main.go
COPYFILE_DISABLE=1 tar --format ustar --no-xattrs --uid 0 --gid 0 -cf ../../nautra/src/androidTest/assets/probe.tar -C $T bin etc tmp data; rm -r $T
