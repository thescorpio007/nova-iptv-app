using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Newtonsoft.Json.Linq;
using Org.BouncyCastle.Crypto.Engines;
using Org.BouncyCastle.Crypto.Modes;
using Org.BouncyCastle.Crypto.Parameters;

namespace Nova.Core
{
    /// <summary>Finds other Nova devices (phone / TV box) on the same Wi-Fi: the same mDNS service
    /// ("_novaiptv._tcp.local", same port 8642) the Android app announces itself on — this PC only
    /// ever browses for them, it doesn't need to announce itself back to send a channel or film.</summary>
    public static class NovaDiscovery
    {
        public const string ServiceType = "_novaiptv._tcp.local";
        private const int Port = 5353;

        public class Found { public string Instance; public string Host; public int Port; }

        public static List<Found> Browse(int waitMs = 3000)
        {
            var ptr = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var srv = new Dictionary<string, Tuple<string, int>>(StringComparer.OrdinalIgnoreCase);
            var a = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            try
            {
                using (var udp = new UdpClient(AddressFamily.InterNetwork))
                {
                    udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                    udp.Client.Bind(new IPEndPoint(IPAddress.Any, 0));
                    udp.JoinMulticastGroup(IPAddress.Parse("224.0.0.251"));
                    udp.Client.ReceiveTimeout = 400;
                    var query = BuildQuery(ServiceType);
                    var ep = new IPEndPoint(IPAddress.Parse("224.0.0.251"), Port);
                    udp.Send(query, query.Length, ep);
                    udp.Send(query, query.Length, ep);
                    var until = DateTime.UtcNow.AddMilliseconds(waitMs);
                    while (DateTime.UtcNow < until)
                    {
                        try
                        {
                            var from = new IPEndPoint(IPAddress.Any, 0);
                            var data = udp.Receive(ref from);
                            Parse(data, ptr, srv, a);
                        }
                        catch (SocketException) { }
                    }
                }
            }
            catch { }
            var found = new List<Found>();
            foreach (var instance in ptr)
            {
                Tuple<string, int> s;
                if (!srv.TryGetValue(instance, out s)) continue;
                string ip;
                if (!a.TryGetValue(s.Item1, out ip)) continue;
                found.Add(new Found { Instance = instance, Host = ip, Port = s.Item2 });
            }
            return found;
        }

        private static byte[] BuildQuery(string name)
        {
            using (var ms = new MemoryStream())
            {
                ms.Write(new byte[] { 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0 }, 0, 12);
                WriteName(ms, name);
                ms.Write(new byte[] { 0, 12 }, 0, 2); // QTYPE=PTR
                ms.Write(new byte[] { 0, 1 }, 0, 2);  // QCLASS=IN
                return ms.ToArray();
            }
        }

        private static void WriteName(Stream s, string name)
        {
            foreach (var label in name.Split('.'))
            {
                if (label.Length == 0) continue;
                var bytes = Encoding.ASCII.GetBytes(label);
                s.WriteByte((byte)bytes.Length);
                s.Write(bytes, 0, bytes.Length);
            }
            s.WriteByte(0);
        }

        private static string ReadName(byte[] buf, ref int pos)
        {
            var sb = new StringBuilder();
            var jumped = false;
            var at = pos;
            var guard = 0;
            while (guard++ < 128 && at < buf.Length)
            {
                int len = buf[at];
                if (len == 0) { at++; break; }
                if ((len & 0xC0) == 0xC0)
                {
                    if (at + 1 >= buf.Length) break;
                    var ptr = ((len & 0x3F) << 8) | buf[at + 1];
                    if (!jumped) { pos = at + 2; jumped = true; }
                    at = ptr;
                    continue;
                }
                at++;
                if (at + len > buf.Length) break;
                if (sb.Length > 0) sb.Append('.');
                sb.Append(Encoding.ASCII.GetString(buf, at, len));
                at += len;
            }
            if (!jumped) pos = at;
            return sb.ToString();
        }

        private static void Parse(byte[] buf, HashSet<string> ptr, Dictionary<string, Tuple<string, int>> srv, Dictionary<string, string> a)
        {
            if (buf.Length < 12) return;
            int qd = (buf[4] << 8) | buf[5];
            int an = (buf[6] << 8) | buf[7];
            int ns = (buf[8] << 8) | buf[9];
            int ar = (buf[10] << 8) | buf[11];
            int pos = 12;
            for (int i = 0; i < qd && pos < buf.Length; i++) { ReadName(buf, ref pos); pos += 4; }
            var total = an + ns + ar;
            for (int i = 0; i < total; i++)
            {
                if (pos >= buf.Length) break;
                var name = ReadName(buf, ref pos);
                if (pos + 10 > buf.Length) break;
                int type = (buf[pos] << 8) | buf[pos + 1];
                int rdlen = (buf[pos + 8] << 8) | buf[pos + 9];
                int rdataStart = pos + 10;
                if (rdataStart + rdlen > buf.Length) break;
                if (type == 12) // PTR
                {
                    var p2 = rdataStart;
                    var target = ReadName(buf, ref p2);
                    if (name.IndexOf("_novaiptv._tcp", StringComparison.OrdinalIgnoreCase) >= 0 && target.Length > 0) ptr.Add(target);
                }
                else if (type == 33 && rdlen >= 6) // SRV
                {
                    int port = (buf[rdataStart + 4] << 8) | buf[rdataStart + 5];
                    var p2 = rdataStart + 6;
                    var target = ReadName(buf, ref p2);
                    srv[name] = Tuple.Create(target, port);
                }
                else if (type == 1 && rdlen == 4) // A
                {
                    var ip = new IPAddress(new[] { buf[rdataStart], buf[rdataStart + 1], buf[rdataStart + 2], buf[rdataStart + 3] }).ToString();
                    a[name] = ip;
                }
                pos = rdataStart + rdlen;
            }
        }
    }

    /// <summary>
    /// 📺 Send to a device: sends what this PC plays to Nova on a phone or TV box (same protocol and shared
    /// AES-GCM encryption as the Android app's own Nova-to-Nova casting) — first time, the other device shows
    /// a 4-digit code typed here; after that every link is sent encrypted with the shared key it gave back.
    /// This PC only ever sends (it doesn't also answer as a receivable device yet).
    /// </summary>
    public static class NovaCast
    {
        public class Tv
        {
            public string Id;
            public string Name;
            public string Host;
            public int Port;
            public bool IsTv;
            public bool Receiving;
            public bool Paired { get { return SecretFor(Id) != null; } }
        }

        private static readonly HttpClient _http = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };

        private static Store _store;
        /// <summary>Must be called once at start-up with the app's Store.</summary>
        public static void Init(Store store) { _store = store; }

        public static string MyId { get { return _store.State.CastDeviceId; } }

        public static string SecretFor(string id)
        {
            CastPeer p;
            return _store != null && _store.State.CastPeers.TryGetValue(id, out p) ? p.Secret : null;
        }

        private static void Remember(string id, string name, string secret)
        {
            if (_store == null) return;
            _store.State.CastPeers[id] = new CastPeer { Name = name, Secret = secret };
            _store.SaveState();
        }

        public static void Forget(string id)
        {
            if (_store == null) return;
            _store.State.CastPeers.Remove(id);
            _store.SaveState();
        }

        /// <summary>The Nova devices on this Wi-Fi that can receive, TV boxes first, last-used first.</summary>
        public static async Task<List<Tv>> FindTvsAsync()
        {
            var found = await Task.Run(() => NovaDiscovery.Browse()).ConfigureAwait(false);
            var list = new List<Tv>();
            foreach (var d in found)
            {
                JObject o;
                try
                {
                    var resp = await _http.GetAsync("http://" + d.Host + ":" + d.Port + "/nova").ConfigureAwait(false);
                    var text = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                    o = JObject.Parse(text);
                }
                catch { continue; }
                var id = (string)o["id"];
                if (string.IsNullOrEmpty(id)) continue;
                list.Add(new Tv
                {
                    Id = id,
                    Name = (string)o["name"] ?? d.Instance,
                    Host = d.Host,
                    Port = d.Port,
                    IsTv = (bool?)o["tv"] ?? false,
                    Receiving = (bool?)o["cast"] ?? true,
                });
            }
            var last = _store != null ? _store.State.LastCastTv : null;
            return list.OrderByDescending(t => t.Id == last).ThenByDescending(t => t.IsTv).ThenByDescending(t => t.Paired).ToList();
        }

        // ------------------------------------------------------------------ encryption (raw AES-256-GCM, the shared secret as the key — no PBKDF2)

        private static string Seal(string text, string secretBase64)
        {
            var key = Convert.FromBase64String(secretBase64);
            var iv = new byte[12];
            using (var rnd = RandomNumberGenerator.Create()) rnd.GetBytes(iv);
            var gcm = new GcmBlockCipher(new AesEngine());
            gcm.Init(true, new AeadParameters(new KeyParameter(key), 128, iv));
            var plain = Encoding.UTF8.GetBytes(text);
            var cipher = new byte[gcm.GetOutputSize(plain.Length)];
            var n = gcm.ProcessBytes(plain, 0, plain.Length, cipher, 0);
            gcm.DoFinal(cipher, n);
            var all = new byte[iv.Length + cipher.Length];
            Buffer.BlockCopy(iv, 0, all, 0, 12);
            Buffer.BlockCopy(cipher, 0, all, 12, cipher.Length);
            return Convert.ToBase64String(all);
        }

        private static string Unseal(string data, string secretBase64)
        {
            try
            {
                var key = Convert.FromBase64String(secretBase64);
                var all = Convert.FromBase64String(data);
                if (all.Length < 13) return null;
                var iv = all.Take(12).ToArray();
                var cipher = all.Skip(12).ToArray();
                var gcm = new GcmBlockCipher(new AesEngine());
                gcm.Init(false, new AeadParameters(new KeyParameter(key), 128, iv));
                var plain = new byte[gcm.GetOutputSize(cipher.Length)];
                var n = gcm.ProcessBytes(cipher, 0, cipher.Length, plain, 0);
                n += gcm.DoFinal(plain, n);
                return Encoding.UTF8.GetString(plain, 0, n);
            }
            catch { return null; }
        }

        // ------------------------------------------------------------------ pairing code proof (PBKDF2-style NovaCrypto, as Android's own pairing)

        private static JObject Base()
        {
            return new JObject { ["phone"] = MyId, ["from"] = "This PC (" + Environment.MachineName + ")" };
        }

        private static async Task<Tuple<int, JObject>> Post(Tv tv, string path, JObject body, int timeoutSec)
        {
            try
            {
                var req = new HttpRequestMessage(HttpMethod.Post, "http://" + tv.Host + ":" + tv.Port + path)
                { Content = new StringContent(body.ToString(), Encoding.UTF8, "application/json") };
                using (var cts = new CancellationTokenSource(TimeSpan.FromSeconds(timeoutSec)))
                {
                    var resp = await _http.SendAsync(req, cts.Token).ConfigureAwait(false);
                    var text = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                    JObject o;
                    try { o = JObject.Parse(text); } catch { o = new JObject(); }
                    return Tuple.Create((int)resp.StatusCode, o);
                }
            }
            catch (Exception e)
            {
                return Tuple.Create(0, new JObject { ["error"] = "Could not reach it (" + e.Message + "). Is Nova open on it, on the same Wi-Fi?" });
            }
        }

        /// <summary>Asks the other device to show a pairing code. Null = shown, else what went wrong.</summary>
        public static async Task<string> AskPairAsync(Tv tv)
        {
            var r = await Post(tv, "/cast/pair", Base(), 10).ConfigureAwait(false);
            if (r.Item1 == 200) return null;
            return (string)r.Item2["error"] ?? ("It answered " + r.Item1);
        }

        /// <summary>Sends the code typed here. Null = paired.</summary>
        public static async Task<string> ConfirmPairAsync(Tv tv, string code)
        {
            var proof = NovaCrypto.Encrypt(MyId, code);
            var body = Base(); body["proof"] = proof;
            var r = await Post(tv, "/cast/pair2", body, 30).ConfigureAwait(false);
            if (r.Item1 != 200) return (string)r.Item2["error"] ?? ("It answered " + r.Item1);
            string secret;
            try { secret = NovaCrypto.Decrypt((string)r.Item2["data"], code); }
            catch { return "Pairing failed — try again."; }
            Remember((string)r.Item2["tv"] ?? tv.Id, (string)r.Item2["name"] ?? tv.Name, secret);
            return null;
        }

        /// <summary>"ok" / "ok-hidden" (it couldn't come to the front: open Nova on it) / "pair" / what went wrong.</summary>
        public static async Task<string> PlayAsync(Tv tv, JObject payload)
        {
            var secret = SecretFor(tv.Id);
            if (secret == null) return "pair";
            var body = Base(); body["data"] = Seal(payload.ToString(), secret);
            var r = await Post(tv, "/cast/play", body, 75).ConfigureAwait(false);
            if (r.Item1 == 200)
            {
                if (_store != null) { _store.State.LastCastTv = tv.Id; _store.SaveState(); }
                return (bool?)r.Item2["shown"] ?? true ? "ok" : "ok-hidden";
            }
            if (r.Item1 == 401) { Forget(tv.Id); return "pair"; }
            return (string)r.Item2["error"] ?? ("It answered " + r.Item1);
        }

        public static async Task ControlAsync(Tv tv, string cmd)
        {
            var secret = SecretFor(tv.Id);
            if (secret == null) return;
            var body = Base(); body["data"] = Seal(new JObject { ["cmd"] = cmd }.ToString(), secret);
            await Post(tv, "/cast/control", body, 5).ConfigureAwait(false);
        }

        /// <summary>What the device is playing now (title/pos/dur/playing), its network speed, idle, or null.</summary>
        public static async Task<JObject> StatusAsync(Tv tv)
        {
            var r = await Post(tv, "/cast/status", Base(), 4).ConfigureAwait(false);
            return r.Item1 == 200 ? r.Item2 : null;
        }

        /// <summary>The payload to send for a plain link (channel / film / series): the link with the headers
        /// it needs, or — for something only on this PC (a local recording) — this PC's own address serving it.</summary>
        public static JObject Payload(string url, string title, bool live, string type, string id, string accountId,
            long positionMs, Dictionary<string, string> headers, string action = "play")
        {
            var o = new JObject
            {
                ["url"] = url,
                ["title"] = title,
                ["live"] = live,
                ["type"] = type ?? (live ? "live" : "movie"),
                ["id"] = id ?? url,
                ["acc"] = accountId ?? "cast",
                ["pos"] = live ? 0 : positionMs,
                ["stream"] = false,
                ["action"] = action,
            };
            if (headers != null && headers.Count > 0)
            {
                var h = new JObject();
                foreach (var kv in headers) h[kv.Key] = kv.Value;
                o["headers"] = h;
            }
            return o;
        }
    }
}
