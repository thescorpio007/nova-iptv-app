using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Threading;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using Nova.Core;

namespace Nova.App
{
    /// <summary>
    /// 🔌 Nova connector: links this Nova to a private GitHub relay (the one Nova Enhance uses) so Claude can read its records
    /// and run a few fixed tests. Off until switched on. Same relay layout as the Android app:
    ///   iptv/&lt;device&gt;/status.md, report.txt, record.log   — uploaded here (links, passwords, account names removed)
    ///   iptv/requests/&lt;id&gt;.json                           — written by Claude: cmd = report | play | devices
    ///   iptv/responses/&lt;id&gt;.md                            — written here after the test (the request file is then deleted)
    /// Only those three commands exist; each is shown to the user first (Accept / Decline; no answer = Decline).
    /// Requests are read only while Nova is open.
    /// </summary>
    public static class NovaConnector
    {
        public const string RepoDefault = "thescorpio007/nova-test-relay";

        public class Prefs
        {
            public bool On;
            public bool Auto = true;
            public bool Tests = true;
            public bool SendRecord = true, SendReport = true, SendHealth = true;
            public string Key = "";
            public string Repo = RepoDefault;
            public long LastUpload, LastPoll;
            /// <summary>🔓 Claude access: on for 24 h, then it switches itself off. Off = every request is ignored.</summary>
            public long AccessUntil;
            public string Error = "", LastRequest = "";
            public List<string> Handled = new List<string>();
        }

        public static Prefs P = new Prefs();
        public static event Action Changed;
        public static string Waiting;

        private static string _file;
        private static HttpClient _http;
        private static Timer _timer;
        private static DateTime _lastProblemUpload = DateTime.MinValue;
        private static int _busy;
        private static string _device;

        public static void Init(string dataFolder)
        {
            _file = Path.Combine(dataFolder, "connector.json");
            try { if (File.Exists(_file)) P = JsonConvert.DeserializeObject<Prefs>(File.ReadAllText(_file)) ?? new Prefs(); } catch { P = new Prefs(); }
            if (P.Handled == null) P.Handled = new List<string>();
            _http = new HttpClient { Timeout = TimeSpan.FromSeconds(30) };
            _device = Regex.Replace(Environment.MachineName.ToLowerInvariant(), "[^a-z0-9]+", "-").Trim('-');
            if (_device.Length == 0) _device = "pc";
            NovaRecord.ProblemHook = Problem;
            _timer = new Timer(_ => Tick(), null, TimeSpan.FromSeconds(15), TimeSpan.FromSeconds(15));
        }

        public static long AccessLeftMs() { return !P.On ? 0 : Math.Max(0, P.AccessUntil - DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()); }
        public static bool AccessOn() { return AccessLeftMs() > 0; }
        public static void SetAccess(bool on)
        {
            P.AccessUntil = on ? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + 24L * 3600000L : 0;
            Save();
        }

        public static void Save()
        {
            try { File.WriteAllText(_file, JsonConvert.SerializeObject(P)); } catch { }
            var c = Changed; if (c != null) c();
        }

        public static string Light()
        {
            if (!P.On) return "⚫";
            if (string.IsNullOrWhiteSpace(P.Key)) return "🟡";
            return string.IsNullOrEmpty(P.Error) ? "🟢" : "🔴";
        }

        public static string Line()
        {
            if (!P.On) return "Off — nothing is sent";
            if (string.IsNullOrWhiteSpace(P.Key)) return "On — paste the relay key to connect";
            if (!string.IsNullOrEmpty(Waiting)) return "Waiting for your answer: " + Waiting;
            if (!string.IsNullOrEmpty(P.Error)) return "Problem: " + P.Error;
            return "Connected · last upload " + (P.LastUpload > 0 ? DateTimeOffset.FromUnixTimeMilliseconds(P.LastUpload).LocalDateTime.ToString("dd/MM HH:mm") : "none yet") +
                   (P.LastRequest.Length > 0 ? " · last request " + P.LastRequest : "") + (AccessOn() ? " · 🔓 access on" : " · 🔒 access off");
        }

        private static bool Foreground()
        {
            try
            {
                return Application.Current.Dispatcher.Invoke(() => Application.Current.Windows.OfType<Window>().Any(w => w.IsVisible && w.WindowState != WindowState.Minimized));
            }
            catch { return false; }
        }

        private static int _tick;

        private static async void Tick()
        {
            try
            {
                if (!P.On || string.IsNullOrWhiteSpace(P.Key)) return;
                _tick++;
                // Access on: look for requests every 15 s while Nova is open. Off: nothing is read.
                if (P.Tests && AccessOn() && Foreground()) await Poll();
                if (P.AccessUntil > 0 && !AccessOn()) { P.AccessUntil = 0; Save(); }  // 24 h over: switch off
                var age = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - P.LastUpload;
                if (_tick % 4 == 0 && P.Auto && age > 3600000) await Upload("hourly");
            }
            catch { }
        }

        private static void Problem()
        {
            if (!P.On || !P.Auto || string.IsNullOrWhiteSpace(P.Key)) return;
            if ((DateTime.UtcNow - _lastProblemUpload).TotalMinutes < 10) return;
            _lastProblemUpload = DateTime.UtcNow;
            Task.Run(async () => { await Task.Delay(15000); await Upload("problem"); });
        }

        // ------------------------------------------------------------------ GitHub
        private static string Api(string path) { return "https://api.github.com/repos/" + P.Repo + "/contents/" + path; }

        private static HttpRequestMessage Req(HttpMethod m, string path)
        {
            var r = new HttpRequestMessage(m, Api(path));
            r.Headers.Authorization = new AuthenticationHeaderValue("Bearer", P.Key);
            r.Headers.Accept.ParseAdd("application/vnd.github+json");
            r.Headers.UserAgent.ParseAdd("NovaIPTV-connector");
            return r;
        }

        private static async Task<Tuple<int, string>> Get(string path)
        {
            using (var resp = await _http.SendAsync(Req(HttpMethod.Get, path)))
                return Tuple.Create((int)resp.StatusCode, await resp.Content.ReadAsStringAsync());
        }

        private static async Task Put(string path, string text, string message)
        {
            var g = await Get(path);
            var o = new JObject { ["message"] = message, ["content"] = Convert.ToBase64String(Encoding.UTF8.GetBytes(text)) };
            if (g.Item1 == 200) { try { o["sha"] = (string)JObject.Parse(g.Item2)["sha"]; } catch { } }
            var rq = Req(HttpMethod.Put, path);
            rq.Content = new StringContent(o.ToString(), Encoding.UTF8, "application/json");
            using (var resp = await _http.SendAsync(rq))
            {
                var c = (int)resp.StatusCode;
                if (c != 200 && c != 201) throw new Exception("GitHub answered " + c + (c == 401 || c == 403 || c == 404 ? " — check the key and its access to the relay" : ""));
            }
        }

        // ------------------------------------------------------------------ cleaning
        /// <summary>Removes everything private: web addresses, passwords, account user names and account names.</summary>
        public static string Clean(string t)
        {
            if (t == null) return "";
            try
            {
                var accs = App.Store.Accounts;
                for (int i = 0; i < accs.Count; i++)
                {
                    var a = accs[i];
                    if (!string.IsNullOrEmpty(a.Password) && a.Password.Length >= 3) t = t.Replace(a.Password, "<password>");
                    if (!string.IsNullOrEmpty(a.Username) && a.Username.Length >= 3) t = t.Replace(a.Username, "<user>");
                    if (!string.IsNullOrEmpty(a.Name) && a.Name.Length >= 3) t = t.Replace(a.Name, "<account " + (i + 1) + ">");
                    try { var h = new Uri(a.Server).Host; if (h.Length >= 4) t = t.Replace(h, "<server " + (i + 1) + ">"); } catch { }
                }
            }
            catch { }
            t = Regex.Replace(t, @"https?://[^\s""'<>)]+", "<link>", RegexOptions.IgnoreCase);
            t = Regex.Replace(t, @"nova-dl://\S+", "<link>");
            t = Regex.Replace(t, @"(?i)(password|passwd|pwd|pass|username|user|token|key)=[^&\s]+", "$1=<hidden>");
            t = Regex.Replace(t, @"\b(?:\d{1,3}\.){3}\d{1,3}\b", "<ip>");
            return t;
        }

        // ------------------------------------------------------------------ upload
        private static string Tail(string file, int max)
        {
            try
            {
                using (var fs = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                {
                    var from = Math.Max(0, fs.Length - max);
                    fs.Seek(from, SeekOrigin.Begin);
                    var b = new byte[fs.Length - from];
                    int n = 0; while (n < b.Length) { var k = fs.Read(b, n, b.Length - n); if (k <= 0) break; n += k; }
                    var s = Encoding.UTF8.GetString(b, 0, n);
                    if (from > 0) { var i = s.IndexOf('\n'); if (i >= 0) s = s.Substring(i + 1); }
                    return s;
                }
            }
            catch { return ""; }
        }

        /// <summary>Sends the cleaned records now. Returns "" when done, else what went wrong.</summary>
        public static async Task<string> Upload(string why)
        {
            if (!P.On || string.IsNullOrWhiteSpace(P.Key)) return "The connector is off or has no key.";
            if (Interlocked.Exchange(ref _busy, 1) == 1) return "Already sending.";
            try
            {
                var d = _device;
                var head = "# Nova IPTV · " + d + "\n\n- sent: " + DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture) + " (device time) · reason: " + why +
                           "\n- Nova " + Brand.Version + " · Windows " + Environment.OSVersion.Version + (Environment.Is64BitOperatingSystem ? " 64-bit" : " 32-bit") +
                           "\n- accounts: " + App.Store.Accounts.Count + "\n";
                await Put("iptv/" + d + "/status.md", Clean(head), "Nova IPTV " + d + " status (" + why + ")");
                if (P.SendRecord)
                {
                    var dir = NovaRecord.Folder();
                    var files = dir == null || !Directory.Exists(dir) ? new string[0]
                        : Directory.GetFiles(dir, "nova-*.log").OrderBy(x => x, StringComparer.Ordinal).Reverse().Take(2).Reverse().ToArray();
                    var sb = new StringBuilder();
                    for (int i = 0; i < files.Length; i++)
                        sb.Append("=== ").Append(Path.GetFileName(files[i])).Append(" ===\n").Append(Tail(files[i], i == files.Length - 1 ? 400000 : 150000)).Append('\n');
                    if (sb.Length > 0) await Put("iptv/" + d + "/record.log", Clean(sb.ToString()), "Nova IPTV " + d + " record (" + why + ")");
                }
                if (P.SendReport)
                {
                    var s = App.Store.Settings;
                    var summary = "accounts " + App.Store.Accounts.Count + ", watchdog " + s.WatchdogMode + ", format " + s.LiveFormat + ", decoding " + (s.HardwareDecoding ? "graphics card" : "processor");
                    var rep = App.Report.Report(3, Brand.Version, summary, P.SendHealth ? App.Store.State.HealthLog : new List<string>(), NovaRecord.Reconnects(), NovaRecord.Where());
                    await Put("iptv/" + d + "/report.txt", Clean(rep), "Nova IPTV " + d + " playback report (" + why + ")");
                }
                else if (P.SendHealth)
                    await Put("iptv/" + d + "/health.txt", Clean(string.Join("\n", App.Store.State.HealthLog)), "Nova IPTV " + d + " health log (" + why + ")");
                P.LastUpload = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(); P.Error = "";
                Save();
                return "";
            }
            catch (Exception e) { P.Error = e.Message; Save(); return e.Message; }
            finally { Interlocked.Exchange(ref _busy, 0); }
        }

        // ------------------------------------------------------------------ requests from Claude
        private static async Task Poll()
        {
            try
            {
                var list = await Get("iptv/requests");
                P.LastPoll = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                if (list.Item1 == 404) { P.Error = ""; Save(); return; }
                if (list.Item1 != 200) { P.Error = "GitHub answered " + list.Item1 + " — check the key"; Save(); return; }
                P.Error = "";
                foreach (var f in JArray.Parse(list.Item2))
                {
                    var name = (string)f["name"] ?? "";
                    if (!name.EndsWith(".json")) continue;
                    var id = name.Substring(0, name.Length - 5);
                    if (P.Handled.Contains(id)) continue;
                    var one = await Get("iptv/requests/" + name);
                    if (one.Item1 != 200) continue;
                    JObject o = null;
                    try { o = JObject.Parse(Encoding.UTF8.GetString(Convert.FromBase64String(((string)JObject.Parse(one.Item2)["content"]).Replace("\n", "")))); } catch { }
                    if (o == null) { Handled(id); continue; }
                    var target = ((string)o["device"] ?? "").ToLowerInvariant();
                    if (target.Length > 0 && target != _device) continue;
                    var args = o["args"] as JObject ?? new JObject();
                    var cmd = (string)o["cmd"] ?? (string)o["tool"] ?? "";
                    if (cmd != "report" && cmd != "play" && cmd != "devices")
                    {
                        Handled(id);
                        await Result(id, "❌ Not allowed: “" + (cmd.Length > 30 ? cmd.Substring(0, 30) : cmd) + "”. Only report, play and devices exist.");
                        await Finish(name, (string)f["sha"]);
                        continue;
                    }
                    Handled(id);
                    var ch = (string)o["channel"] ?? (string)args["channel"] ?? "";
                    if (ch.Length > 60) ch = ch.Substring(0, 60);
                    int secs = o["seconds"] != null ? (int)o["seconds"] : args["seconds"] != null ? (int)args["seconds"] : 60;
                    int accN = o["account"] != null ? (int)o["account"] : args["account"] != null ? (int)args["account"] : 0;
                    await Handle(id, cmd, ch, Math.Max(15, Math.Min(300, secs)), accN);
                    await Finish(name, (string)f["sha"]);
                }
                Save();
            }
            catch (Exception e) { P.Error = e.Message; Save(); }
        }

        private static void Handled(string id)
        {
            P.Handled.Add(id);
            if (P.Handled.Count > 200) P.Handled.RemoveRange(0, P.Handled.Count - 200);
            Save();
        }

        /// <summary>Like Nova Glucose: once answered, the request file is deleted from the relay.</summary>
        private static async Task Finish(string name, string sha)
        {
            if (string.IsNullOrEmpty(sha)) return;
            try
            {
                var rq = Req(HttpMethod.Delete, "iptv/requests/" + name);
                rq.Content = new StringContent(new JObject { ["message"] = "done " + name.Replace(".json", ""), ["sha"] = sha }.ToString(), Encoding.UTF8, "application/json");
                (await _http.SendAsync(rq)).Dispose();
            }
            catch { }
        }

        private static async Task Result(string id, string text)
        {
            try { await Put("iptv/responses/" + id + ".md", Clean("# Result · " + id + " · " + _device + "\n\n" + text + "\n"), "Nova IPTV result " + id); } catch { }
        }

        private static async Task Handle(string id, string cmd, string channel, int seconds, int account)
        {
            var what = cmd == "report" ? "Send the records to Claude now"
                : cmd == "play" ? "Play “" + channel + "” for " + seconds + " s and report how it went"
                : "Check which Nova devices answer on this network";
            if (cmd == "report" && AccessOn())
            {
                // Access is on: reading the records needs no box — only a notice on the screen.
                P.LastRequest = DateTime.Now.ToString("dd/MM HH:mm") + " (report)";
                try { Application.Current.Dispatcher.Invoke(() => { var mw = Application.Current.MainWindow as MainWindow; if (mw != null) mw.Toast("🔌 Claude is reading the records (access on)"); }); } catch { }
                var rr = await Upload("asked by Claude (access on)");
                await Result(id, rr.Length == 0 ? "✔ Records uploaded to iptv/" + _device + "/ (access was on, so no box was shown; a notice was)." : "⚠ " + rr);
                Save();
                return;
            }
            Waiting = what; var c = Changed; if (c != null) c();
            bool yes = false;
            try
            {
                yes = await Application.Current.Dispatcher.InvokeAsync(() =>
                    NovaDialog.AskTimed(Application.Current.MainWindow, "🔌 Claude asks for a test",
                        what + "\n\nOnly this fixed test runs. Nothing else on this PC is read or changed. No answer = No.", "✔ Accept", "✖ Decline", 60, false)).Task;
            }
            catch { }
            Waiting = null;
            P.LastRequest = DateTime.Now.ToString("dd/MM HH:mm") + " (" + cmd + ")";
            if (!yes) { await Result(id, "✖ The user declined (or did not answer within 60 s). Nothing was run."); Save(); return; }
            string text;
            if (cmd == "report") { var r = await Upload("asked by Claude"); text = r.Length == 0 ? "✔ Records uploaded to iptv/" + _device + "/." : "⚠ " + r; }
            else if (cmd == "play") text = await PlayTest(channel, seconds, account);
            else text = "Device check on Windows: this PC is “" + Environment.MachineName + "” — Windows Nova does not pair with other Nova devices yet, so there is nothing to ping.";
            await Result(id, text);
            Save();
        }

        private static async Task<string> PlayTest(string channel, int seconds, int account)
        {
            if (channel.Length == 0) return "⚠ No channel name in the request.";
            LiveChannel found = null;
            int ai = 0;
            foreach (var a in App.Store.Accounts)
            {
                ai++;
                if (account > 0 && ai != account) continue;
                try
                {
                    var all = await App.Catalog.AllChannels(a);
                    found = all.FirstOrDefault(x => x.Name != null && x.Name.IndexOf(channel, StringComparison.OrdinalIgnoreCase) >= 0);
                    if (found != null) break;
                }
                catch { }
            }
            if (found == null) return "⚠ No live channel matching “" + channel + "” was found in the accounts of this PC.";
            var from = DateTime.Now;
            await Application.Current.Dispatcher.InvokeAsync(() => { var _ = PlayerWindow.Play(Application.Current.MainWindow, new List<PlayItem> { PlayItem.Of(found) }, 0); });
            await Task.Delay(seconds * 1000);
            await Application.Current.Dispatcher.InvokeAsync(() =>
            {
                foreach (var w in Application.Current.Windows.OfType<PlayerWindow>().ToList()) { try { w.Close(); } catch { } }
            });
            await Task.Delay(3000);
            var lines = NovaRecord.Since(from).Take(120);
            return "▶ Played “" + found.Name + "” for " + seconds + " s (started by the connector; closed afterwards).\n\n**Record during the test**\n```\n" + string.Join("\n", lines) + "\n```";
        }
    }
}
