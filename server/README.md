# Use Hermes on your own server

[فارسی](README.fa.md)

The Hermes app can connect to Hermes Agent running on your own Linux server. The connection goes only through your private Tailscale network:

- Hermes stays on `127.0.0.1` on the server. No port is opened to the internet.
- Only devices signed in to your Tailscale account can reach it, over an encrypted connection.
- Tailscale is built into the app, so you don't need the Tailscale app on your phone.

## You need

- A Linux server with systemd (Ubuntu, Debian, …) where [Hermes Agent](https://github.com/NousResearch/hermes-agent) is installed.
- A free [Tailscale](https://tailscale.com) account.

## 1. Set up the server (one command)

On the server, as the user Hermes is installed for:

```sh
curl -fsSL https://raw.githubusercontent.com/traveler3022/Hermes-Pocket/main/server/setup.sh | sudo bash
```

If you are logged in as root, leave out `sudo`. The script ([setup.sh](setup.sh)):

1. installs Tailscale if it is missing and prints a sign-in link. Open it and log in with the account you will use in the app.
2. If Tailscale prints a link to turn on HTTPS, open it and turn HTTPS on. The script waits.
3. gives Hermes a username, a password and a signing secret, saved in `~/.hermes-remote.env` and `~/.hermes/.env` (only that user can read them),
4. turns on the gateway Webapp on `127.0.0.1` and runs Hermes as the `hermes-gateway` service, so it starts again after a reboot,
5. shares it inside your tailnet with `tailscale serve`,
6. opens a pairing door for 15 minutes: the first phone that asks while signed in to Tailscale with the server's own account gets the login by itself. Tailscale itself says which account a request comes from. After one phone, or 15 minutes, the door closes and removes itself.

At the end it prints the username and password. Running it again is safe: the login is kept, and the door opens again for 15 minutes.

## 2. Connect the app

In the app, open **Settings → Server**:

1. Tap **Sign in to Tailscale** and log in with the same account as the server.
2. Tap your server in the device list, then **Connect**. Within 15 minutes of step 1 the app signs in by itself. If the setup command is still running, the app waits for it.
3. Later, or for another phone: run the setup command again, then tap **Connect**. Or tap **Enter the login by hand**, enter the username and password from step 1 and tap **Sign in**.

The app keeps the login encrypted on the phone and signs in again by itself.

## Change the password

```sh
curl -fsSL https://raw.githubusercontent.com/traveler3022/Hermes-Pocket/main/server/setup.sh | sudo bash -s -- --new-password
```

Every device is signed out and needs the new password once.

Other options: `--username NAME` (name for a new login, default `admin`), `--user NAME` (the Linux user Hermes belongs to), `--port N` (default `9120`).

## Check, stop, remove

```sh
hermes gateway status                      # is it running?
sudo tailscale serve status                # must say "tailnet only"
hermes -p default config set webapp.enabled false && hermes -p default gateway restart
sudo tailscale serve --https=443 off
```

## Safety rules

- Never run `tailscale funnel` for Hermes: Funnel puts it on the internet. The script stops the gateway when it finds Funnel on.
- Never set `webapp.host` to `0.0.0.0`, and never put Hermes behind nginx or another public proxy. Hermes can run any command on the server.
- Tip: turn on **Device approval** in the Tailscale admin console, so every new device needs your OK.

## Troubleshooting

- **"Hostname … not verified"** with some other certificate: Tailscale Serve is off, so the connection reached another web server on the machine. Run the setup command again.
- **"Can't find ….ts.net"**: the app is signed in to a different Tailscale account than the server.
- The first connection can take up to a minute while Tailscale gets the HTTPS certificate.
- A test with curl **from the server itself** never goes through Tailscale Serve, so it can show the wrong certificate even when everything works. Test from another device in your tailnet.
