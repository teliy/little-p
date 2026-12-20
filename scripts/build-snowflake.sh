#!/usr/bin/env bash
# Legacy entry point kept so older CI configs (and old README snippets) keep
# working. All the real logic now lives in build-transports.sh, which builds
# BOTH transports: libsnowflake-client.so and libobfs4proxy.so.
exec bash "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/build-transports.sh" "$@"
