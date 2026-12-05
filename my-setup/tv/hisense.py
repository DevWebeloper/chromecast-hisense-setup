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

Keys: KEY_POWER KEY_UP KEY_DOWN KEY_LEFT KEY_RIGHT KEY_OK KEY_RETURNS KEY_HOME KEY_MENU
      KEY_VOLUMEUP KEY_VOLUMEDOWN KEY_MUTE KEY_EXIT KEY_PLAY KEY_PAUSE KEY_STOP
      KEY_FORWARDS KEY_BACK KEY_CHANNELUP KEY_CHANNELDOWN KEY_0..KEY_9 KEY_SUBTITLE
"""
import concurrent.futures, hashlib, ipaddress, json, os, socket, ssl, sys, time
import paho.mqtt.client as m

HERE = os.path.dirname(os.path.abspath(__file__))
LAST = os.path.join(HERE, ".last_host")


def port_open(h, port, t=0.4):
    try:
        socket.create_connection((h, port), t).close()
        return True
    except OSError:
        return False


def scan():
    """Every address of this PC's /24 with the TV's MQTT port (36669) open, those with DIAL (3367) first."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.connect(("192.0.2.1", 9))   # no packet is sent: this only picks the outgoing interface
    me = s.getsockname()[0]
    s.close()
    hosts = [str(h) for h in ipaddress.ip_network(me + "/24", strict=False).hosts() if str(h) != me]
    with concurrent.futures.ThreadPoolExecutor(64) as ex:
        found = [h for h, ok in zip(hosts, ex.map(lambda h: port_open(h, 36669), hosts)) if ok]
    return sorted(found, key=lambda h: not port_open(h, 3367))


def find_host():
    if os.environ.get("HISENSE_HOST"):
        return os.environ["HISENSE_HOST"]
    try:
        last = open(LAST).read().strip()
        if port_open(last, 36669, 1):
            return last
    except OSError:
        pass
    found = scan()
    if not found:
        sys.exit("No Hisense TV found on the network (is it on?)")
    open(LAST, "w").write(found[0])
    return found[0]


HOST = None if sys.argv[1:2] == ["scan"] else find_host()
UUID = "c1:a0:de:5c:00:02"  # not 01: that one is the Chromecast bridge's, and the TV keeps one connection per client id
CID = f"{UUID}$his${hashlib.md5(('38D65DC30F45109A369A86FCE866A85B$' + UUID).encode()).hexdigest().upper()[:6]}_vidaacommon_001"
QUIET = ("voicetype", "hotelmodechange", "getdeviceinfo")

replies = {}


def connect(show=True):
    c = m.Client(m.CallbackAPIVersion.VERSION2, client_id=CID, protocol=m.MQTTv311)
    c.username_pw_set("hisenseservice", "multimqttservice")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    ctx.load_cert_chain(os.path.join(HERE, "keys/rcm_certchain_pem.cer"),
                        os.path.join(HERE, "keys/rcm_pem_privkey.pkcs8"))
    c.tls_set_context(ctx)

    def onmsg(c, ud, msg):
        if any(q in msg.topic for q in QUIET):
            return
        p = msg.payload.decode(errors="replace")
        replies[msg.topic.rsplit("/", 1)[-1]] = p
        if show:
            print("<<", msg.topic.rsplit("/", 1)[-1], p[:400].replace("\n", "").replace("\t", ""))

    c.on_connect = lambda c, ud, f, rc, pr: c.subscribe("/remoteapp/mobile/#")
    c.on_message = onmsg
    c.connect(HOST, 36669, 10)
    c.loop_start()
    time.sleep(1.2)
    return c


def pub(c, svc, act, pl=""):
    c.publish(f"/remoteapp/tv/{svc}/{CID}/actions/{act}", pl)


def main(argv):
    if len(argv) < 2 or argv[1] in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    cmd, args = argv[1], argv[2:]
    if cmd == "scan":
        found = scan()
        print("\n".join(found) if found else "No Hisense TV found")
        if found:
            open(LAST, "w").write(found[0])
        return
    if cmd == "pair":
        c = connect()
        pub(c, "ui_service", "vidaa_app_connect",
            json.dumps({"app_version": 2, "connect_result": 0, "device_type": "Mobile App"}))
        pin = input("PIN shown on the TV: ").strip()
        pub(c, "ui_service", "authenticationcode", json.dumps({"authNum": pin}))
        time.sleep(3)
        ok = '"result":1' in replies.get("authenticationcode", "")
        print("paired" if ok else "pairing failed")
        return 0 if ok else 1
    c = connect(show=(cmd == "info"))
    if cmd == "key":
        for k in args:
            pub(c, "remote_service", "sendkey", k if k.startswith("KEY_") else "KEY_" + k.upper())
            time.sleep(0.4)
    elif cmd in ("source", "chromecast"):
        src = "HDMI2" if cmd == "chromecast" else args[0].upper()
        pub(c, "ui_service", "changesource", json.dumps({"sourceid": src}))
    elif cmd == "volume":
        pub(c, "platform_service", "changevolume", str(int(args[0])))
    elif cmd == "app":
        pub(c, "ui_service", "applist")
        time.sleep(2)
        apps = json.loads(replies.get("applist", "[]"))
        want = " ".join(args).lower()
        hit = next((a for a in apps if a["name"].lower() == want), None) or \
            next((a for a in apps if want in a["name"].lower()), None)
        if not hit:
            print("no app matching", want, "- try: hisense.py info")
            return 1
        pub(c, "ui_service", "launchapp",
            json.dumps({"appId": hit["appId"], "name": hit["name"], "url": hit["url"]}))
        print("launching", hit["name"])
    elif cmd == "info":
        for svc, act in (("ui_service", "gettvstate"), ("platform_service", "getvolume"),
                         ("ui_service", "sourcelist"), ("ui_service", "applist")):
            pub(c, svc, act)
            time.sleep(1.5)
    else:
        print("unknown command", cmd)
        return 1
    time.sleep(1.5)
    c.loop_stop()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
