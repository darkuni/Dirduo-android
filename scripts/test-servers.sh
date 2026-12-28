#!/bin/bash
# Real servers for ServersTest, on a throwaway CI machine only: it adds a user and turns on SSH passwords.
set -e
[ "$CI" = true ] || { echo "CI only"; exit 1; }
sudo apt-get update -qq
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq samba openssh-server python3-venv >/dev/null
sudo useradd -m -s /bin/bash dduser
echo 'dduser:dirduo-pass' | sudo chpasswd
echo 'PasswordAuthentication yes' | sudo tee /etc/ssh/sshd_config.d/00-dirduo.conf >/dev/null
sudo mkdir -p /run/sshd; sudo systemctl restart ssh
sudo mkdir -p /srv/share; sudo chown dduser /srv/share
printf '[global]\nsmb ports = 445 4450\nserver min protocol = SMB2\nmap to guest = never\n[share]\npath = /srv/share\nread only = no\nvalid users = dduser\n' | sudo tee /etc/samba/smb.conf >/dev/null
printf 'dirduo-pass\ndirduo-pass\n' | sudo smbpasswd -s -a dduser
sudo systemctl stop nmbd 2>/dev/null || true; sudo systemctl restart smbd
python3 -m venv /tmp/v; /tmp/v/bin/pip -q install pyftpdlib pyOpenSSL wsgidav cheroot
mkdir -p /tmp/ftp /tmp/ftps /tmp/dav
openssl req -x509 -newkey rsa:2048 -nodes -days 9 -subj /CN=t -keyout /tmp/k.pem -out /tmp/c.pem 2>/dev/null; cat /tmp/k.pem /tmp/c.pem > /tmp/kc.pem
cat > /tmp/ftp.py <<'P'
import sys
from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.handlers import FTPHandler, TLS_FTPHandler
from pyftpdlib.servers import ThreadedFTPServer
tls = sys.argv[1] == "tls"
H = TLS_FTPHandler if tls else FTPHandler
H.authorizer = DummyAuthorizer(); H.authorizer.add_user("dduser", "dirduo-pass", sys.argv[3], perm="elradfmwMT")
if tls: H.certfile = "/tmp/kc.pem"; H.tls_control_required = H.tls_data_required = True
ThreadedFTPServer(("127.0.0.1", int(sys.argv[2])), H).serve_forever()
P
printf 'host: 127.0.0.1\nport: 8088\nprovider_mapping:\n  "/": "/tmp/dav"\nhttp_authenticator:\n  accept_basic: true\n  accept_digest: false\n  default_to_digest: false\nsimple_dc:\n  user_mapping:\n    "*":\n      dduser:\n        password: dirduo-pass\n' > /tmp/dav.yaml
nohup /tmp/v/bin/python /tmp/ftp.py plain 2121 /tmp/ftp >/tmp/ftp.log 2>&1 &
nohup /tmp/v/bin/python /tmp/ftp.py tls 2122 /tmp/ftps >/tmp/ftps.log 2>&1 &
nohup /tmp/v/bin/wsgidav -c /tmp/dav.yaml >/tmp/dav.log 2>&1 &
for p in 22 445 4450 2121 2122 8088; do for i in $(seq 20); do (echo > /dev/tcp/127.0.0.1/$p) 2>/dev/null && { echo "port $p up"; continue 2; }; sleep 1; done; echo "::error::nothing on port $p"; exit 1; done
