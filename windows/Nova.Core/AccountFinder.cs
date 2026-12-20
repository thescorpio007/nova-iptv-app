using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace Nova.Core
{
    /// <summary>
    /// 🔎 Find my account: reads any pasted text — a link, a whole Wireshark / PCAPdroid capture dumped as
    /// text, a shared message — and pulls out every Xtream-shaped address (server, username, password), so
    /// an account can be found and added without typing anything. Same patterns as the Android app's own
    /// AccountFinder: host:port/user/pass/id, /live|movie|series|timeshift/user/pass/id.ext,
    /// get.php?username=&amp;password=, player_api.php?username=&amp;password=.
    /// </summary>
    public static class AccountFinder
    {
        public class Candidate
        {
            public string Server;
            public string Username;
            public string Password;
            public override string ToString() { return Server + "  (" + Username + ")"; }
        }

        private static readonly Regex UrlRegex = new Regex(@"https?://[^\s""'<>\\]+", RegexOptions.IgnoreCase);
        private static readonly HashSet<string> Kinds = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { "live", "movie", "series", "timeshift" };

        /// <summary>Candidate accounts guessed from every http(s) address found in text (at most 8, de-duplicated).</summary>
        public static List<Candidate> Find(string text)
        {
            var found = new List<Candidate>();
            if (string.IsNullOrWhiteSpace(text)) return found;
            var urls = UrlRegex.Matches(text).Cast<Match>().Select(m => m.Value.TrimEnd(',', ';', ')', ']', '.'))
                .Concat(FromRawRequests(text)).Distinct().ToList();

            var direct = new List<Candidate>();
            foreach (var raw in urls)
            {
                Uri u;
                if (!Uri.TryCreate(raw, UriKind.Absolute, out u)) continue;
                var server = u.Scheme + "://" + u.Authority;
                var q = ParseQuery(u.Query);
                string user, pass;
                if (q.TryGetValue("username", out user) && q.TryGetValue("password", out pass) && user.Length > 0)
                {
                    direct.Add(new Candidate { Server = server, Username = user, Password = pass });
                    continue;
                }
                // Anywhere in the path: /user/pass/id(.ext), optionally preceded by a kind word (live/movie/series/timeshift).
                var segs = u.AbsolutePath.Trim('/').Split('/');
                for (int i = 0; i < segs.Length; i++)
                {
                    var uIdx = Kinds.Contains(segs[i]) ? i + 1 : i;
                    if (uIdx + 1 >= segs.Length) continue;
                    var user2 = segs[uIdx];
                    var pass2 = segs[uIdx + 1];
                    if (user2.Length == 0 || pass2.Length == 0 || user2.IndexOf('.') >= 0 || pass2.IndexOf('.') >= 0) continue;
                    direct.Add(new Candidate { Server = server, Username = user2, Password = pass2 });
                }
            }
            var seen = new HashSet<string>();
            foreach (var c in direct)
            {
                var key = (c.Server + "|" + c.Username + "|" + c.Password).ToLowerInvariant();
                if (seen.Add(key)) found.Add(c);
            }
            // Last resort: a long number found in the text, tried as both username and password on servers seen without credentials.
            if (found.Count == 0)
            {
                var hosts = urls.Select(raw => { Uri u; return Uri.TryCreate(raw, UriKind.Absolute, out u) ? u.Scheme + "://" + u.Authority : null; })
                    .Where(h => h != null).Distinct().Take(3).ToList();
                var numbers = Regex.Matches(text, @"\b\d{6,}\b").Cast<Match>().Select(m => m.Value).Distinct().Take(3).ToList();
                foreach (var h in hosts) foreach (var n in numbers) found.Add(new Candidate { Server = h, Username = n, Password = n });
            }
            return found.Take(8).ToList();
        }

        /// <summary>Rebuilds "http://host/path" from a raw "GET /path HTTP/1.1" + "Host: server" pair (a capture
        /// or pasted ASCII dump with no http:// in it at all).</summary>
        private static IEnumerable<string> FromRawRequests(string text)
        {
            var lines = text.Replace("\r\n", "\n").Split('\n');
            var found = new List<string>();
            for (int i = 0; i < lines.Length; i++)
            {
                var m = Regex.Match(lines[i], @"^(?:GET|POST)\s+(\S+)\s+HTTP/1\.[01]", RegexOptions.IgnoreCase);
                if (!m.Success) continue;
                var path = m.Groups[1].Value;
                string host = null;
                for (int j = i + 1; j < Math.Min(lines.Length, i + 12); j++)
                {
                    var hm = Regex.Match(lines[j], @"^Host:\s*(\S+)", RegexOptions.IgnoreCase);
                    if (hm.Success) { host = hm.Groups[1].Value.Trim(); break; }
                    if (lines[j].Trim().Length == 0) break;
                }
                if (host != null) found.Add("http://" + host + path);
            }
            return found;
        }

        private static Dictionary<string, string> ParseQuery(string query)
        {
            var d = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            if (string.IsNullOrEmpty(query)) return d;
            foreach (var p in query.TrimStart('?').Split('&'))
            {
                var eq = p.IndexOf('=');
                if (eq <= 0) continue;
                try { d[Uri.UnescapeDataString(p.Substring(0, eq))] = Uri.UnescapeDataString(p.Substring(eq + 1)); }
                catch { }
            }
            return d;
        }

        /// <summary>Tests a candidate against player_api.php. Item1 = found working.</summary>
        public static async Task<Tuple<bool, string>> TestAsync(XtreamApi api, Candidate c, CancellationToken ct)
        {
            if (string.IsNullOrEmpty(c.Username)) return Tuple.Create(false, "No credentials found at this address.");
            try
            {
                var account = new Account { Server = c.Server, Username = c.Username, Password = c.Password };
                var info = await api.Authenticate(account, ct).ConfigureAwait(false);
                return Tuple.Create(true, "✓ Active · " + info.Summary);
            }
            catch (Exception e) { return Tuple.Create(false, "✗ " + e.Message); }
        }
    }
}
