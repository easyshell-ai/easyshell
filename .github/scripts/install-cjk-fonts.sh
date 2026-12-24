#!/usr/bin/env bash
set -euo pipefail

fonts=(fonts-noto-cjk fonts-wqy-zenhei)
options=()

# A slowly streaming mirror never triggers APT's connection timeout. Bound
# downloads separately so a timeout cannot interrupt dpkg during installation.
fetch_fonts() {
  sudo timeout -k 10s 2m apt-get "${options[@]}" update &&
    sudo timeout -k 10s 2m apt-get "${options[@]}" --download-only \
      --no-install-recommends -y install "${fonts[@]}"
}

if ! fetch_fonts; then
  echo "::warning::CJK font download failed or timed out; retrying via the Ubuntu archive"
  source_list=$(mktemp --suffix=.list)
  trap 'rm -f "$source_list"' EXIT
  printf '%s\n' 'deb [signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] https://archive.ubuntu.com/ubuntu noble main universe' > "$source_list"
  options=(-o "Dir::Etc::sourcelist=$source_list" -o Dir::Etc::sourceparts=- -o APT::Get::List-Cleanup=false)
  fetch_fonts
fi

sudo apt-get "${options[@]}" --no-download --no-install-recommends -y install "${fonts[@]}"
test -s /usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc
test -s /usr/share/fonts/truetype/wqy/wqy-zenhei.ttc
