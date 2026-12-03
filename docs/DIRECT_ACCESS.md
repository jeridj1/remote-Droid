# Letting the assistant work on ellis directly

Sometimes the loop of "run a command on ellis, read the status block, tell me what it says"
is the slowest part of a fix. This is the optional shortcut: the assistant gets a route to
the phone through the Linux machine on your desk, instead of through you.

It is optional and it is reversible. Deleting the node from the tailnet, or just never typing
`rd-open`, puts you back exactly where you are now.

## Why a computer in the middle

The assistant runs in a throwaway cloud machine with no route into your house, so it cannot
reach ellis on its own. Your Linux box can reach ellis, so the cloud machine joins your
tailnet, and the Linux box is the only thing it is allowed to talk to. Then:

- the phone is on the end of a `adb` cable or a Wi-Fi connection to that box, and
- `adb` on that box can show logcat, pull `/data/adb/remotedroid/session.log`, install APKs and
  screenshot the phone, without a single copy-paste through chat.

## One-time setup on the Linux machine

Debian or Ubuntu. Normal user, not root; it asks for sudo itself.

```sh
curl -fsSL https://raw.githubusercontent.com/jeridj1/remote-Droid/main/tools/rd-bridge.sh -o rd-bridge.sh
less rd-bridge.sh          # optional, it is the whole script
bash rd-bridge.sh
```

It installs `adb`, `openssh-server` and Tailscale, joins the tailnet (it prints a browser link
to approve), writes an ssh setting that listens **on the tailnet address only**, and creates
two commands:

| Command | What it does |
| --- | --- |
| `rd-open` | Starts ssh on the tailnet only, starts the adb server, prints what the box can see. With an argument it also does `adb connect <ip>:5555`. |
| `rd-close` | Stops ssh and kills the adb server. |

`rd-open`/`rd-close` land in `~/.local/bin`, so a new terminal can call them by name.

Nothing is enable-and-start: ssh is installed but **stopped**, and only the tailnet address is
ever listened on. Password login and root login are off; the only way in is a key.

## The two things only you can do

1. **Add the assistant's key.** It gives you one public key line in chat; append it with:

   ```sh
   printf '%s\n' '<the key line>' >> ~/.ssh/authorized_keys
   ```

   Public keys are safe to paste anywhere. Nothing secret crosses the chat.

2. **Approve the assistant's node.** When you say go, the assistant starts Tailscale in its
   own machine without a key, which makes Tailscale print a `https://login.tailscale.com/a/…`
   link. The assistant puts that link in chat; you open it and approve. That approval is the
   per-session permission: the assistant signs its node out when the session is over, so the
   next session needs a fresh approval.

## A session, start to finish

```text
you    rd-open                       # or: rd-open 100.x.y.z   (ellis over the tailnet)
you    tell the assistant it is open
agent  ssh into the box, then: adb devices -l / adb shell / adb logcat
agent  adb -s <serial> pull /data/adb/remotedroid/session.log
you    rd-close
```

Once inside, the useful ones are `adb devices -l`, `adb logcat -d -t 200`, `adb shell getprop`,
`adb shell 'cat /data/adb/remotedroid/session.log'`, `adb exec-out screencap -p > shot.png` and
`adb install -r <apk>`. The phone prompts once for USB debugging authorisation; tick "always
allow from this computer" and the box keeps it.

## Limits, stated plainly

- **The box has to be able to see the phone.** Either ellis is plugged into it over USB, or
  ellis has a working tailnet session of its own (`rd-open 100.x.y.z` → `adb connect`), which
  is the thing that is currently failing. USB is the honest way to debug a broken session.
- **The assistant cannot test any of this from its side.** It has no Debian machine and no
  phone. The script is written carefully and syntax-checked, and the first real run is the
  first real run.
- **The cloud machine is disposable.** A new chat can be a new machine, so the assistant's
  Tailscale node and the login approval are per chat, not per phone. The Debian side is set up
  once and stays.
- **If the box's tailnet address ever changes**, `sshd` will refuse to start. Re-run
  `bash rd-bridge.sh` and it writes the address again.
