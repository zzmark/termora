#!/bin/sh
set -eu

USER_NAME="${USER_NAME:-foo}"
USER_PASSWORD="${USER_PASSWORD:-pass}"
PASSWORD_ACCESS="${PASSWORD_ACCESS:-true}"
PUBLIC_KEY="${PUBLIC_KEY:-}"
HOST_KEY_TYPES="${HOST_KEY_TYPES:-}"

if [ -z "$HOST_KEY_TYPES" ]; then
    if ssh -Q key 2>/dev/null | grep -qx "ssh-mldsa44-ed25519"; then
        HOST_KEY_TYPES="ssh-mldsa44-ed25519,ed25519,ecdsa,rsa"
    else
        HOST_KEY_TYPES="ed25519,ecdsa,rsa"
    fi
fi

if ! id -u "$USER_NAME" >/dev/null 2>&1; then
    adduser -D -s /bin/sh "$USER_NAME"
fi

if [ -n "$USER_PASSWORD" ]; then
    printf '%s:%s\n' "$USER_NAME" "$USER_PASSWORD" | chpasswd
else
    # Unlock Alpine's default '!' shadow password so public-key login works when password is empty
    sed -i "s/^${USER_NAME}:!:/${USER_NAME}:*:/" /etc/shadow
fi

HOME_DIR="/home/${USER_NAME}"
SSH_DIR="${HOME_DIR}/.ssh"
AUTH_KEYS="${SSH_DIR}/authorized_keys"

mkdir -p "$SSH_DIR"
chmod 700 "$SSH_DIR"
: > "$AUTH_KEYS"
if [ -n "$PUBLIC_KEY" ]; then
    printf '%s\n' "$PUBLIC_KEY" > "$AUTH_KEYS"
fi
chmod 600 "$AUTH_KEYS"
chown -R "${USER_NAME}:${USER_NAME}" "$HOME_DIR"

rm -f /etc/ssh/ssh_host_*_key*

HOST_KEY_LINES=""
OLD_IFS="$IFS"
IFS=','
for raw_type in $HOST_KEY_TYPES; do
    key_type="$(printf '%s' "$raw_type" | tr -d '[:space:]')"
    [ -z "$key_type" ] && continue
    if [ "$key_type" = "mldsa44-ed25519" ]; then
        key_type="ssh-mldsa44-ed25519"
    fi
    key_path="/etc/ssh/ssh_host_${key_type}_key"
    ssh-keygen -q -t "$key_type" -N "" -f "$key_path"
    HOST_KEY_LINES="${HOST_KEY_LINES}HostKey ${key_path}
"
done
IFS="$OLD_IFS"

if [ -z "$HOST_KEY_LINES" ]; then
    echo "No host keys configured" >&2
    exit 1
fi

PASS_AUTH="no"
if [ "$PASSWORD_ACCESS" = "true" ]; then
    PASS_AUTH="yes"
fi

cat > /etc/ssh/sshd_config <<EOF
Port 2222
ListenAddress 0.0.0.0
${HOST_KEY_LINES}PermitRootLogin no
PubkeyAuthentication yes
AuthorizedKeysFile .ssh/authorized_keys
PasswordAuthentication ${PASS_AUTH}
KbdInteractiveAuthentication no
AllowAgentForwarding yes
AllowTcpForwarding yes
GatewayPorts yes
X11Forwarding yes
Subsystem sftp internal-sftp
LogLevel INFO
EOF

exec /usr/sbin/sshd -D -e
