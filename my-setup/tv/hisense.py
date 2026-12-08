#!/usr/bin/env python3
"""Control a Hisense VIDAA TV over its local MQTT remote API (port 36669).

This PC is already paired with the TV (client uuid below). Usage:

  hisense.py key KEY_VOLUMEUP [KEY_OK ...]   press remote keys
  hisense.py source HDMI2                    switch input (TV, HDMI1-3, AVS)
  hisense.py app Netflix                     launch a VIDAA app by name
  hisense.py volume 20                       set volume 0-100
  hisense.py info                            state, volume, inputs, apps
  hisense.py chromecast                      switch to the Chromecast (HDMI2)
  hisense.py pair                            pair again (prompts for the on-screen PIN)
  hisense.py scan                            find the TV on the network (also done automatically)

The TV's address comes from HISENSE_HOST, else the last one found (.last_host), else a subnet scan.
A TV that is not answering yet (still starting) is tried again for HISENSE_WAIT seconds (default 10).
When something fails: one line on stderr and exit code 1 (2 for a wrong command line).

Keys: KEY_POWER KEY_UP KEY_DOWN KEY_LEFT KEY_RIGHT KEY_OK KEY_RETURNS KEY_HOME KEY_MENU
      KEY_VOLUMEUP KEY_VOLUMEDOWN KEY_MUTE KEY_EXIT KEY_PLAY KEY_PAUSE KEY_STOP
      KEY_FORWARDS KEY_BACK KEY_CHANNELUP KEY_CHANNELDOWN KEY_0..KEY_9 KEY_SUBTITLE
"""
import concurrent.futures, fcntl, hashlib, ipaddress, json, os, socket, ssl, sys, threading, time
import paho.mqtt.client as m

HERE = os.path.dirname(os.path.abspath(__file__))
LAST = os.path.join(HERE, ".last_host")
PORT = 36669
# How long to keep trying a TV that is not answering yet: its MQTT service comes up some seconds after the
# screen does, and after a power cut it may also come back at a new address. pc-display sets a longer wait,
# since it runs this in the background just as the PC and the TV wake up.
try:
    WAIT = float(os.environ.get("HISENSE_WAIT") or 10)
except ValueError:
    WAIT = 10.0


class Fail(Exception):
    """A failure to report as one line. retry=True: the TV may simply not be up yet, so trying again can help."""

    def __init__(self, msg, retry=False):
        super().__init__(msg)
        self.retry = retry


def port_open(h, port, t=0.4):
    try:
        socket.create_connection((h, port), t).close()
        return True
    except OSError:
        return False


def scan():
    """Every address of this PC's /24 with the TV's MQTT port (36669) open, those with DIAL (3367) first."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.0.2.1", 9))   # no packet is sent: this only picks the outgoing interface
        me = s.getsockname()[0]
    except OSError as e:
        # Right after the PC wakes its network can still be down: worth another try, not a traceback.
        raise Fail("this PC has no network yet (%s)" % (e.strerror or e), retry=True)
    finally:
        s.close()
    hosts = [str(h) for h in ipaddress.ip_network(me + "/24", strict=False).hosts() if str(h) != me]
    with concurrent.futures.ThreadPoolExecutor(64) as ex:
        found = [h for h, ok in zip(hosts, ex.map(lambda h: port_open(h, PORT), hosts)) if ok]
    return sorted(found, key=lambda h: not port_open(h, 3367))


def remember(host):
    try:
        with open(LAST, "w") as f:
            f.write(host)
    except OSError:
        pass   # the file only saves the next run a scan


def find_host():
    if os.environ.get("HISENSE_HOST"):
        return os.environ["HISENSE_HOST"]
    try:
        last = open(LAST).read().strip()
    except OSError:
        last = ""
    if last and port_open(last, PORT, 1):
        return last
    found = scan()
    if not found:
        raise Fail("no Hisense TV found on the network (is it on?)", retry=True)
    remember(found[0])
    return found[0]


UUID = "c1:a0:de:5c:00:02"  # not 01: that one is the Chromecast bridge's, and the TV keeps one connection per client id
CID = f"{UUID}$his${hashlib.md5(('38D65DC30F45109A369A86FCE866A85B$' + UUID).encode()).hexdigest().upper()[:6]}_vidaacommon_001"
QUIET = ("voicetype", "hotelmodechange", "getdeviceinfo")

replies = {}
heard = threading.Event()   # set by any message from the TV: proof that it talks to this client


def lock():
    """Lets one run at a time talk to the TV. Two runs share the client id, and the TV keeps one connection per
    id: a second run (a button pressed twice) would cut the first off mid-command, and then both get lost.
    Waiting in line also makes the last press the one that wins."""
    try:
        f = open(os.path.join(HERE, ".lock"), "w")
    except OSError:
        return None   # cannot write here: run without the lock, as before
    end = time.monotonic() + WAIT + 15   # the run ahead may itself be waiting WAIT seconds for the TV
    while True:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return f
        except OSError:
            if time.monotonic() > end:
                raise Fail("another hisense.py is still talking to the TV")
            time.sleep(0.1)


def close(c):
    try:
        c.disconnect()
    except Exception:
        pass
    c.loop_stop()


def connect_once(show):
    host = find_host()
    # reconnect_on_failure=False: a lost connection must come back here as an error, not be patched up behind
    # this script's back after the command was already dropped.
    c = m.Client(m.CallbackAPIVersion.VERSION2, client_id=CID, protocol=m.MQTTv311, reconnect_on_failure=False)
    c.username_pw_set("hisenseservice", "multimqttservice")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    try:
        ctx.load_cert_chain(os.path.join(HERE, "keys/rcm_certchain_pem.cer"),
                            os.path.join(HERE, "keys/rcm_pem_privkey.pkcs8"))
    except OSError as e:
        raise Fail("cannot read the TV client certificate in %s/keys (%s)" % (HERE, e.strerror or e))
    c.tls_set_context(ctx)

    answered, subscribed, state = threading.Event(), threading.Event(), {}

    def onconnect(c, ud, flags, rc, props):
        state["rc"] = rc
        if not rc.is_failure:
            c.subscribe("/remoteapp/mobile/#")
        answered.set()

    def ondisconnect(c, ud, flags, rc, props):
        answered.set()   # wakes the wait below when the TV hangs up instead of answering

    def onmsg(c, ud, msg):
        heard.set()
        if any(q in msg.topic for q in QUIET):
            return
        p = msg.payload.decode(errors="replace")
        replies[msg.topic.rsplit("/", 1)[-1]] = p
        if show:
            print("<<", msg.topic.rsplit("/", 1)[-1], p[:400].replace("\n", "").replace("\t", ""))

    c.on_connect = onconnect
    c.on_disconnect = ondisconnect
    c.on_subscribe = lambda c, ud, mid, rcs, props: subscribed.set()
    c.on_message = onmsg
    try:
        # 10 is the MQTT keepalive. paho gives the TCP connect 5 s and the TLS handshake the keepalive (10 s),
        # so a TV that is off or half started cannot hang this.
        c.connect(host, PORT, 10)
    except OSError as e:   # refused, timed out, no route, TLS trouble
        raise Fail("the TV at %s does not answer on port %d (%s)" % (host, PORT, e.strerror or e), retry=True)
    c.loop_start()
    # Wait for the TV's answer to CONNECT instead of sleeping a fixed time: right after it starts the TV can
    # take the connection and stay silent, and a refusal has to be seen, not slept through.
    if not answered.wait(8):
        close(c)
        raise Fail("the TV at %s took the connection but did not answer (still starting?)" % host, retry=True)
    rc = state.get("rc")
    if rc is None:
        close(c)
        raise Fail("the TV at %s closed the connection before answering" % host, retry=True)
    if rc.is_failure:
        close(c)
        raise Fail("the TV refused this client (%s): pair again with: hisense.py pair" % rc)
    subscribed.wait(2)   # so replies are not missed; a TV that never confirms the subscription still gets the command
    return c


def connect(show=True):
    """Finds the TV and connects. While it is not answering yet, tries again every 2 s for WAIT seconds."""
    end = time.monotonic() + WAIT
    told = False
    while True:
        try:
            return connect_once(show)
        except Fail as e:
            if not e.retry or time.monotonic() + 2 >= end:
                raise
            if not told and sys.stderr.isatty():   # a person is watching: say why nothing is happening
                print("hisense.py: %s; trying for %d s more" % (e, end - time.monotonic()), file=sys.stderr)
                told = True
            time.sleep(2)


def pub(c, svc, act, pl=""):
    """Publishes one action and waits until it is on the wire, so a connection lost on the way is an error."""
    info = c.publish(f"/remoteapp/tv/{svc}/{CID}/actions/{act}", pl)
    if info.rc == m.MQTT_ERR_SUCCESS:
        info.wait_for_publish(5)
        if info.is_published():
            return
    raise Fail("lost the connection to the TV before %s was sent" % act, retry=True)


def usage(msg):
    print("hisense.py: %s (see hisense.py --help)" % msg, file=sys.stderr)
    return 2


def run(argv):
    if len(argv) < 2 or argv[1] in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    cmd, args = argv[1], argv[2:]
    if cmd == "scan":
        found = scan()
        if not found:
            raise Fail("no Hisense TV found on the network (is it on?)")
        print("\n".join(found))
        remember(found[0])
        return 0
    # Check the command line before touching the network: a typo should not cost a connection or a traceback.
    if cmd not in ("pair", "key", "source", "chromecast", "volume", "app", "info"):
        return usage("unknown command " + cmd)
    if cmd in ("key", "source", "app") and not args:
        return usage(cmd + " needs a name")
    if cmd == "volume" and not (len(args) == 1 and args[0].isdigit() and int(args[0]) <= 100):
        return usage("volume needs a number from 0 to 100")
    held = lock()   # kept until this process ends
    if cmd == "pair":
        c = connect()
        pub(c, "ui_service", "vidaa_app_connect",
            json.dumps({"app_version": 2, "connect_result": 0, "device_type": "Mobile App"}))
        try:
            pin = input("PIN shown on the TV: ").strip()
        except EOFError:
            raise Fail("no PIN typed")
        pub(c, "ui_service", "authenticationcode", json.dumps({"authNum": pin}))
        time.sleep(3)
        ok = '"result":1' in replies.get("authenticationcode", "")
        print("paired" if ok else "pairing failed")
        close(c)
        return 0 if ok else 1
    c = connect(show=(cmd == "info"))
    if cmd == "key":
        for k in args:
            pub(c, "remote_service", "sendkey", k if k.startswith("KEY_") else "KEY_" + k.upper())
            time.sleep(0.4)
    elif cmd in ("source", "chromecast", "volume"):
        if cmd == "volume":
            svc, act, pl = "platform_service", "changevolume", str(int(args[0]))
        else:
            src = "HDMI2" if cmd == "chromecast" else args[0].upper()
            svc, act, pl = "ui_service", "changesource", json.dumps({"sourceid": src})
        try:
            pub(c, svc, act, pl)
        except Fail:
            # The connection went just as the command left (the TV restarting its network). Sending the same
            # input or volume twice is harmless, so connect and send once more. Keys are never re-sent.
            close(c)
            c = connect(show=False)
            pub(c, svc, act, pl)
    elif cmd == "app":
        pub(c, "ui_service", "applist")
        time.sleep(2)
        try:
            apps = json.loads(replies.get("applist", "[]"))
        except ValueError:
            apps = []
        want = " ".join(args).lower()
        hit = next((a for a in apps if a.get("name", "").lower() == want), None) or \
            next((a for a in apps if want in a.get("name", "").lower()), None)
        if not hit:
            close(c)
            raise Fail("no app matching %s - try: hisense.py info" % want)
        pub(c, "ui_service", "launchapp",
            json.dumps({"appId": hit.get("appId"), "name": hit["name"], "url": hit.get("url")}))
        print("launching", hit["name"])
    elif cmd == "info":
        for svc, act in (("ui_service", "gettvstate"), ("platform_service", "getvolume"),
                         ("ui_service", "sourcelist"), ("ui_service", "applist")):
            pub(c, svc, act)
            time.sleep(1.5)
    if cmd != "info":
        # Asks the TV for its state only to hear it answer: a TV that no longer knows this client (after a
        # reset or a firmware update) takes commands and drops them without a word. Sent after the command so
        # the command itself is never held up.
        pub(c, "ui_service", "gettvstate")
    time.sleep(1.5)
    close(c)
    if not heard.is_set():
        if cmd == "info":
            raise Fail("connected, but the TV sent nothing back: it may need pairing again (hisense.py pair)")
        # Not an error: the command was sent and may well have worked. Say it, so a dead pairing is not silent.
        print("hisense.py: %s sent, but the TV sent nothing back; if nothing happened, pair again "
              "(hisense.py pair)" % cmd, file=sys.stderr)
    return 0


def main(argv):
    try:
        return run(argv)
    except Fail as e:
        print("hisense.py: %s" % e, file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main(sys.argv))
