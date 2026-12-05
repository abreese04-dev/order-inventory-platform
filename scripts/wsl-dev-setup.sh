#!/usr/bin/env bash
# One-time WSL Ubuntu setup: Docker Engine + JDK 21 (for running Testcontainers/Compose builds inside WSL).
# Run from an Ubuntu terminal (from the repo root):  sudo bash scripts/wsl-dev-setup.sh
set -euo pipefail

# The account that will run docker: whoever invoked sudo.
TARGET_USER="${SUDO_USER:?run this script with sudo from your normal user account}"

# Docker Engine + Compose plugin via Docker's official install script
curl -fsSL https://get.docker.com -o /tmp/get-docker.sh
sh /tmp/get-docker.sh

# Let the normal user run docker without sudo
usermod -aG docker "$TARGET_USER"

# JDK 21 inside WSL so Maven/Testcontainers run next to the Docker daemon
apt-get update
apt-get install -y openjdk-21-jdk-headless

systemctl enable --now docker
docker run --rm hello-world
docker compose version
java -version
echo "Done. Close and reopen the Ubuntu terminal (or run 'wsl --shutdown' from Windows) so the docker group applies."
