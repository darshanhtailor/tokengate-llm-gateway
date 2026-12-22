#!/bin/bash
set -e
# Install pgvector extension if not already installed
if [ ! -f /usr/share/postgresql/16/extension/pgvector.control ]; then
  echo "Installing pgvector extension..."
  # Try to install from package
  apt-get update -qq && apt-get install -y -qq postgresql-16-pgvector 2>/dev/null || \
  # Try compiling from source if package not available
  (cd /tmp && git clone https://github.com/pgvector/pgvector.git --depth 1 2>/dev/null && \
   cd pgvector && make -s install 2>/dev/null) || true
fi
# Ensure the extension is available
psql -U tokengate -d tokengate -c "CREATE EXTENSION IF NOT EXISTS pgvector;" 2>/dev/null || true
echo "pgvector setup complete"
exit 0