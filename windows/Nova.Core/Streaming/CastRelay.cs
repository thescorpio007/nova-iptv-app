using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

namespace Nova.Core.Streaming
{
    /// <summary>
    /// A small reverse-proxy reachable from the whole Wi-Fi (StreamHub's own server only answers 127.0.0.1, which
    /// another TV on the network can't reach), used only for casting to a non-Nova TV (DLNA): a live channel is
    /// handed over as a continuous MPEG-TS feed from Nova's own disk buffer — many built-in DLNA renderers (Samsung
    /// included) simply refuse an HLS (.m3u8) playlist — a film/series is served growing as Nova downloads it
    /// (Range requests work, so the TV can pause / seek), and a plain link is proxied as-is with its headers, with
    /// an HLS playlist rewritten so every segment and key keeps going through this same relay too (the TV has no
    /// way to send a Referer/User-Agent some providers need, and this also keeps the account's own link off the
    /// Wi-Fi in the raw address handed to the TV).
    /// </summary>
    public sealed class CastRelay : IDisposable
    {
        private sealed class LiveTarget { public LiveLease Lease; }
        private sealed class VodTarget { public VodLease Lease; public string Ext; }
        private sealed class DirectTarget { public string Url; public Dictionary<string, string> Headers; public bool Playlist; }

        private readonly object _lock = new object();
        private readonly Dictionary<string, object> _targets = new Dictionary<string, object>();
        private readonly TcpListener _listener;
        private readonly Thread _accept;
        private volatile bool _stopped;

        public int Port { get; private set; }

        /// <summary>Last time any target actually handed bytes to a TV (so the caller can free this relay once idle).</summary>
        public DateTime LastServed { get; private set; }

        /// <summary>Total bytes handed to any TV so far (for a simple "upload speed" line: sample twice, a few seconds apart).</summary>
        public long BytesSentTotal;

        public CastRelay()
        {
            _listener = new TcpListener(IPAddress.Any, 0);
            _listener.Start(16);
            Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
            LastServed = DateTime.UtcNow;
            _accept = new Thread(AcceptLoop) { IsBackground = true, Name = "Nova cast relay" };
            _accept.Start();
        }

        private void Touch() { LastServed = DateTime.UtcNow; }

        /// <summary>This PC's own address on the Wi-Fi (site-local IPv4), or null when there isn't one.</summary>
        public static string LocalAddress()
        {
            try
            {
                foreach (var ni in System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != System.Net.NetworkInformation.OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType == System.Net.NetworkInformation.NetworkInterfaceType.Loopback) continue;
                    foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                        if (IPAddress.IsLoopback(ua.Address)) continue;
                        var b = ua.Address.GetAddressBytes();
                        var site = b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254);
                        if (site) return ua.Address.ToString();
                    }
                }
            }
            catch { }
            return null;
        }

        private string Base
        {
            get { var a = LocalAddress(); return a == null ? null : "http://" + a + ":" + Port.ToString(CultureInfo.InvariantCulture); }
        }

        private static string NewToken() { return Guid.NewGuid().ToString("N"); }

        /// <summary>A live channel, as a continuous video/mp2t feed from Nova's own disk buffer.</summary>
        public string WrapLive(LiveLease lease)
        {
            var b = Base; if (b == null) return null;
            var token = NewToken();
            lock (_lock) _targets[token] = new LiveTarget { Lease = lease };
            return b + "/live/" + token + ".ts";
        }

        /// <summary>A film / episode, served growing as Nova downloads it (Range requests work).</summary>
        public string WrapVod(VodLease lease, string ext)
        {
            var b = Base; if (b == null) return null;
            var token = NewToken();
            var safeExt = string.IsNullOrEmpty(ext) ? "mp4" : new string(ext.Where(char.IsLetterOrDigit).ToArray());
            if (safeExt.Length == 0) safeExt = "mp4";
            lock (_lock) _targets[token] = new VodTarget { Lease = lease, Ext = safeExt };
            return b + "/vod/" + token + "." + safeExt;
        }

        /// <summary>A plain link, proxied as-is with its headers; an .m3u8 playlist is rewritten to route every
        /// segment / key through this relay too.</summary>
        public string WrapDirect(string url, Dictionary<string, string> headers)
        {
            var b = Base; if (b == null) return null;
            var token = NewToken();
            var playlist = url.IndexOf(".m3u8", StringComparison.OrdinalIgnoreCase) >= 0;
            lock (_lock) _targets[token] = new DirectTarget { Url = url, Headers = headers ?? new Dictionary<string, string>(), Playlist = playlist };
            return b + "/relay/" + token + (playlist ? "/p.m3u8" : "/f");
        }

        public void Forget(string token) { lock (_lock) _targets.Remove(token); }

        // ------------------------------------------------------------------ the server

        private void AcceptLoop()
        {
            while (!_stopped)
            {
                TcpClient c;
                try { c = _listener.AcceptTcpClient(); }
                catch { if (_stopped) return; Thread.Sleep(50); continue; }
                var t = new Thread(() => { try { Serve(c); } catch { } finally { try { c.Close(); } catch { } } })
                { IsBackground = true, Name = "Nova cast client" };
                t.Start();
            }
        }

        private static bool ClientGone(TcpClient c)
        {
            try
            {
                var sock = c.Client;
                return sock == null || (sock.Poll(0, SelectMode.SelectRead) && sock.Available == 0);
            }
            catch { return true; }
        }

        private static List<string> ReadHead(NetworkStream s)
        {
            var lines = new List<string>();
            var sb = new StringBuilder();
            int b;
            while ((b = s.ReadByte()) >= 0)
            {
                if (b == '\n')
                {
                    var line = sb.ToString().TrimEnd('\r');
                    sb.Clear();
                    if (line.Length == 0) return lines.Count > 0 ? lines : null;
                    lines.Add(line);
                    if (lines.Count > 100) return null;
                }
                else sb.Append((char)b);
            }
            return null;
        }

        private static void Send(Stream s, string text)
        {
            var b = Encoding.ASCII.GetBytes(text);
            s.Write(b, 0, b.Length);
            s.Flush();
        }

        private void Serve(TcpClient client)
        {
            client.NoDelay = true;
            client.SendTimeout = 60000;
            var s = client.GetStream();
            var head = ReadHead(s);
            if (head == null) return;
            var first = head[0].Split(' ');
            if (first.Length < 2) return;
            var method = first[0].ToUpperInvariant();
            var target = first[1];
            string range = null;
            foreach (var h in head.Skip(1))
            {
                if (h.StartsWith("Range:", StringComparison.OrdinalIgnoreCase)) range = h.Substring(6).Trim();
            }
            var parts = target.Trim('/').Split('/');
            if (parts.Length < 2) { Send(s, "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"); return; }
            var kind = parts[0];
            var token = parts[1].Split('.')[0];
            object route;
            lock (_lock) _targets.TryGetValue(token, out route);
            Func<bool> gone = () => _stopped || ClientGone(client);
            var live = route as LiveTarget;
            if (kind == "live" && live != null) { ServeLive(s, method, live, gone); return; }
            var vod = route as VodTarget;
            if (kind == "vod" && vod != null) { ServeVod(s, method, range, vod, gone); return; }
            var direct = route as DirectTarget;
            if (kind == "relay" && direct != null)
            {
                if (direct.Playlist) ServePlaylist(s, method, direct);
                else ServeDirectFile(s, method, direct, gone);
                return;
            }
            Send(s, "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        }

        private static string DlnaHeaders(bool seekable)
        {
            return "contentFeatures.dlna.org: *\r\ntransferMode.dlna.org: " + (seekable ? "Interactive" : "Streaming") + "\r\n";
        }

        private static string MimeFor(string ext)
        {
            switch ((ext ?? "").ToLowerInvariant())
            {
                case "ts": return "video/mp2t";
                case "mkv": return "video/x-matroska";
                case "webm": return "video/webm";
                default: return "video/mp4";
            }
        }

        private void ServeLive(NetworkStream s, string method, LiveTarget t, Func<bool> gone)
        {
            Send(s, "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nCache-Control: no-cache\r\n" + DlnaHeaders(false) + "Connection: close\r\n\r\n");
            if (method == "HEAD") return;
            var relay = t.Lease.Relay;
            relay.WaitForCushion(2, 15000, gone);
            var pos = relay.LiveStartOffset(2);
            var buf = new byte[64 * 1024];
            relay.ReaderOpened(true, "cast-relay");
            var opened = DateTime.UtcNow;
            long sent = 0;
            try
            {
                while (!gone())
                {
                    var n = relay.Read(ref pos, buf, 0, buf.Length, gone);
                    if (n <= 0) break;
                    s.Write(buf, 0, n);
                    sent += n;
                    Interlocked.Add(ref BytesSentTotal, n);
                    Touch();
                }
            }
            finally { relay.ReaderClosed(true, (DateTime.UtcNow - opened).TotalSeconds, sent); }
        }

        private void ServeVod(NetworkStream s, string method, string range, VodTarget t, Func<bool> gone)
        {
            var file = t.Lease.File;
            if (!file.WaitReady(45000)) { Send(s, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"); return; }
            var length = file.Length;
            long from = 0, to = length - 1;
            var partial = false;
            if (range != null && range.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase))
            {
                var spec = range.Substring(6).Split(',')[0].Trim();
                var dash = spec.IndexOf('-');
                if (dash >= 0)
                {
                    var a = spec.Substring(0, dash).Trim();
                    var bPart = spec.Substring(dash + 1).Trim();
                    long x;
                    if (a.Length == 0 && long.TryParse(bPart, out x)) from = Math.Max(0, length - x);
                    else
                    {
                        if (long.TryParse(a, out x)) from = x;
                        if (bPart.Length > 0 && long.TryParse(bPart, out x)) to = Math.Min(length - 1, x);
                    }
                    partial = true;
                }
            }
            if (from >= length)
            {
                Send(s, "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + length + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            var count = to - from + 1;
            var head = new StringBuilder();
            head.Append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            head.Append("Content-Type: ").Append(MimeFor(t.Ext)).Append("\r\nAccept-Ranges: bytes\r\n");
            head.Append("Content-Length: ").Append(count.ToString(CultureInfo.InvariantCulture)).Append("\r\n");
            if (partial) head.Append("Content-Range: bytes ").Append(from).Append('-').Append(to).Append('/').Append(length).Append("\r\n");
            head.Append(DlnaHeaders(true));
            head.Append("Connection: close\r\n\r\n");
            Send(s, head.ToString());
            if (method == "HEAD") return;
            Interlocked.Increment(ref file.Readers);
            try
            {
                var buf = new byte[64 * 1024];
                var pos = from;
                while (pos <= to && !gone())
                {
                    var n = file.Read(pos, buf, 0, (int)Math.Min(buf.Length, to - pos + 1), gone);
                    if (n <= 0) break;
                    s.Write(buf, 0, n);
                    pos += n;
                    Interlocked.Add(ref BytesSentTotal, n);
                    Touch();
                }
            }
            finally { Interlocked.Decrement(ref file.Readers); }
        }

        private void ServeDirectFile(NetworkStream s, string method, DirectTarget t, Func<bool> gone)
        {
            try
            {
                using (var r = RawHttp.Open(t.Url, t.Headers, -1, 12000, 20000))
                {
                    var head = new StringBuilder();
                    head.Append("HTTP/1.1 ").Append(r.Status).Append(' ').Append(string.IsNullOrEmpty(r.Reason) ? "OK" : r.Reason).Append("\r\n");
                    string ct;
                    head.Append("Content-Type: ").Append(r.Headers.TryGetValue("Content-Type", out ct) && !string.IsNullOrEmpty(ct) ? ct : "application/octet-stream").Append("\r\n");
                    if (r.ContentLength >= 0) head.Append("Content-Length: ").Append(r.ContentLength.ToString(CultureInfo.InvariantCulture)).Append("\r\n");
                    head.Append("Connection: close\r\n\r\n");
                    Send(s, head.ToString());
                    if (method == "HEAD") return;
                    var buf = new byte[64 * 1024];
                    while (!gone())
                    {
                        var n = r.Body.Read(buf, 0, buf.Length);
                        if (n <= 0) break;
                        s.Write(buf, 0, n);
                        Interlocked.Add(ref BytesSentTotal, n);
                        Touch();
                    }
                }
            }
            catch { }
        }

        private void ServePlaylist(NetworkStream s, string method, DirectTarget t)
        {
            try
            {
                var text = HttpPolicy.ReadText(t.Url, t.Headers);
                var baseUri = new Uri(t.Url);
                var lines = text.Replace("\r\n", "\n").Split('\n');
                var sb = new StringBuilder();
                foreach (var raw in lines)
                {
                    if (raw.Length == 0) { sb.Append('\n'); continue; }
                    if (raw.StartsWith("#EXT-X-KEY") || raw.StartsWith("#EXT-X-MAP"))
                    {
                        var line = Regex.Replace(raw, "URI=\"([^\"]+)\"", m =>
                        {
                            var abs = new Uri(baseUri, m.Groups[1].Value).AbsoluteUri;
                            var wrapped = WrapDirect(abs, t.Headers) ?? abs;
                            return "URI=\"" + wrapped + "\"";
                        });
                        sb.Append(line).Append('\n');
                        continue;
                    }
                    if (raw.StartsWith("#")) { sb.Append(raw).Append('\n'); continue; }
                    var absUri = new Uri(baseUri, raw.Trim()).AbsoluteUri;
                    sb.Append(WrapDirect(absUri, t.Headers) ?? absUri).Append('\n');
                }
                var body = Encoding.UTF8.GetBytes(sb.ToString());
                Send(s, "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nCache-Control: no-cache\r\nContent-Length: " + body.Length.ToString(CultureInfo.InvariantCulture) + "\r\nConnection: close\r\n\r\n");
                if (method != "HEAD") { s.Write(body, 0, body.Length); s.Flush(); }
            }
            catch { try { Send(s, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"); } catch { } }
        }

        public void Dispose()
        {
            _stopped = true;
            try { _listener.Stop(); } catch { }
            lock (_lock) _targets.Clear();
        }
    }
}
