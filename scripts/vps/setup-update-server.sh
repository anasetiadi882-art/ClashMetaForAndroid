#!/usr/bin/env bash
set -euo pipefail

DOMAIN="${1:-}"
if [[ -z "$DOMAIN" ]]; then
    read -rp "Masukkan domain/subdomain (sudah diarahkan A-record ke IP VPS ini): " DOMAIN
fi

if [[ -z "$DOMAIN" ]]; then
    echo "Error: domain tidak boleh kosong."
    exit 1
fi

WEB_ROOT="/var/www/rzk-updates"
NGINX_SITE="/etc/nginx/sites-available/rzk-updates"

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y nginx certbot python3-certbot-nginx

mkdir -p "$WEB_ROOT"
chown -R www-data:www-data "$WEB_ROOT"
chmod 755 "$WEB_ROOT"

cat > "$NGINX_SITE" <<EOF
server {
    listen 80;
    listen [::]:80;
    server_name ${DOMAIN};

    root ${WEB_ROOT};
    client_max_body_size 250M;

    location = /version.json {
        add_header Cache-Control "no-store, no-cache, must-revalidate, max-age=0" always;
        default_type application/json;
        try_files \$uri =404;
    }

    location ~* \.apk$ {
        types { application/vnd.android.package-archive apk; }
        default_type application/vnd.android.package-archive;
        add_header Content-Disposition "attachment";
        try_files \$uri =404;
    }

    location / {
        try_files \$uri =404;
    }
}
EOF

ln -sf "$NGINX_SITE" /etc/nginx/sites-enabled/rzk-updates
rm -f /etc/nginx/sites-enabled/default
nginx -t
systemctl enable nginx
systemctl restart nginx

if command -v ufw >/dev/null 2>&1 && ufw status | grep -q "Status: active"; then
    ufw allow 'Nginx Full' || true
fi

echo "Memasang sertifikat HTTPS Let's Encrypt untuk ${DOMAIN}..."
certbot --nginx -d "${DOMAIN}" --non-interactive --agree-tos --register-unsafely-without-email --redirect

cat > "${WEB_ROOT}/version.json" <<EOF
{
  "versionCode": 211038,
  "versionName": "2.11.38",
  "apkUrl": "https://${DOMAIN}/rzkstore-universal.apk",
  "sha256": "",
  "changelog": "Rilis awal server update Rzk Store.",
  "forceUpdate": false
}
EOF
chown www-data:www-data "${WEB_ROOT}/version.json"

echo ""
echo "Setup selesai!"
echo "Manifest URL : https://${DOMAIN}/version.json"
echo "Folder APK   : ${WEB_ROOT}"
