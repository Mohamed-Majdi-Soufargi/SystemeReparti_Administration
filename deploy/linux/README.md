# Worker node w3 on an Ubuntu VM

The three Docker workers (w0..w2) share one machine. w3 is a real, separate Linux node: this is what makes the
distributed claim credible, and where the Linux-administration deliverables live.
Commands below are for Windows PowerShell unless a section says "on the VM".

## 1. The VM
- Ubuntu Server 22.04 or 24.04, 2 vCPU, 3 GB RAM, 15 GB disk. Install the OpenSSH server.
- Network adapter: **Bridged**, so the VM gets an address on your LAN.
- On the VM, note its login and address:  `whoami`  and  `ip -4 -br addr`
- On Windows, note the LAN address of this machine:  `ipconfig`  (IPv4 of the active adapter)

## 2. Let the VM reach the stack (PowerShell as administrator)
    New-NetFirewallRule -DisplayName "marketplace broker+api" -Direction Inbound -Protocol TCP -LocalPort 61616,61617,8080,8081 -Action Allow
Check from the VM (replace the address with this machine's LAN address):
    timeout 3 bash -c '</dev/tcp/192.168.1.11/61616' && echo broker reachable
    timeout 3 bash -c '</dev/tcp/192.168.1.11/8080' && echo api reachable

## 3. SSH key login (PowerShell). Set ONE variable with your VM login and address, then paste the rest as is
    $vm = "ubuntu@192.168.1.50"
    scp $env:USERPROFILE\.ssh\id_ed25519.pub ${vm}:/tmp/mkt.pub
    ssh $vm "mkdir -p ~/.ssh && cat /tmp/mkt.pub >> ~/.ssh/authorized_keys && rm /tmp/mkt.pub && chmod 700 ~/.ssh && chmod 600 ~/.ssh/authorized_keys"
    ssh $vm "echo key login works"
The first two commands ask for the VM password, the last one must not.

## 4. Install (PowerShell, from the repo root, after `docker compose ... up -d --build`)
    powershell -ExecutionPolicy Bypass -File scripts\deploy-agent.ps1 -Target $vm -Install -HostIp 192.168.1.11
Defaults give w3 / department C / 1500m / 1536 MB / 2 slots (the plan's table). Check http://localhost:3000: w3 appears.
(Linux / WSL users: `scripts/deploy-agent.sh USER@VM_IP --install --host-ip HOST_IP` does the same.)

## 5. Lock it down (on the VM)
    sudo bash /tmp/marketplace-install/scripts/firewall.sh --host-ip 192.168.1.11 --admin-cidr 192.168.1.0/24 --allow-web
    sudo ADMIN_USER=$(whoami) bash /tmp/marketplace-install/scripts/harden-ssh.sh
Use your own LAN in `--admin-cidr`. Test a second SSH login before closing the first one.

## 6. Everyday commands (on the VM)
    systemctl status marketplace-agent
    journalctl -u marketplace-agent -f
    sudo -u agent /opt/marketplace/healthcheck.sh
    bash /tmp/marketplace-install/scripts/compare-metrics.sh
    sudo systemctl stop marketplace-agent        # failure demo: the tasks of w3 are retried elsewhere
Update the worker later (PowerShell): `powershell -ExecutionPolicy Bypass -File scripts\deploy-agent.ps1 -Target $vm`
