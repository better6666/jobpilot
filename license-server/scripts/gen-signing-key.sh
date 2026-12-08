#!/usr/bin/env bash
# 生成 Ed25519 签名密钥对：
#   .signing-key.b64 -> 卡密服务端私钥（PKCS#8 DER, base64），只在本机保存，勿提交
#   终端打印的公钥    -> 粘到 Java 的 LicenseSigner.DEFAULT_PUBLIC_KEY
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

openssl genpkey -algorithm ED25519 -out "$tmp/key.pem"
openssl pkey -in "$tmp/key.pem" -outform DER -out "$tmp/key.der"
openssl pkey -in "$tmp/key.pem" -pubout -outform DER -out "$tmp/pub.der"

base64 < "$tmp/key.der" | tr -d '\n' > .signing-key.b64
chmod 600 .signing-key.b64

echo "私钥已写入 .signing-key.b64（勿提交）"
echo "部署：wrangler secret put SIGNING_KEY < .signing-key.b64"
echo "公钥（粘到 LicenseSigner.DEFAULT_PUBLIC_KEY）："
base64 < "$tmp/pub.der" | tr -d '\n'
echo
