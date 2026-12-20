using System;
using System.Collections.Generic;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;
using System.Threading.Tasks;
using Nova.Core;
using Nova.Core.Streaming;

namespace Nova.App
{
    /// <summary>
    /// 📺 Send to a device: finds other Nova devices (phone / box) and plain DLNA TVs on the same Wi-Fi, and
    /// sends what's playing to one of them. A Nova device gets pairing (once) and a small remote-control panel
    /// afterward; a DLNA TV just plays, like any DLNA-cast app (no pairing, no remote). Built entirely in code
    /// (no XAML) so this lives in one file, the same way Android's own cast screens are one file each.
    /// </summary>
    public sealed class CastWindow : Window
    {
        private readonly Window _owner;
        private readonly PlayItem _item;
        private readonly long _posMs;

        private readonly StackPanel _root = new StackPanel { Margin = new Thickness(18) };
        private readonly TextBlock _status = new TextBlock
        { Foreground = Brushes.White, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 10), FontSize = 14 };
        private readonly StackPanel _list = new StackPanel();
        private readonly StackPanel _sentPanel = new StackPanel { Visibility = Visibility.Collapsed };
        private readonly TextBlock _speedLine = new TextBlock { Foreground = Brushes.LightGray, FontSize = 12.5, Margin = new Thickness(0, 8, 0, 0) };

        private NovaCast.Tv _activeTv;
        private UpnpCast.Renderer _activeRenderer;
        private LiveLease _liveLease;
        private VodLease _vodLease;
        private DispatcherTimer _statusTimer;
        private DispatcherTimer _speedTimer;
        private long _speedBaseline = -1;
        private DateTime _speedBaselineAt;
        private bool _closed;
        private int _round;

        private CastWindow(Window owner, PlayItem item, long posMs)
        {
            _owner = owner;
            _item = item;
            _posMs = posMs;
            Owner = owner;
            Title = "Send to a device";
            Width = 480;
            SizeToContent = SizeToContent.Height;
            MaxHeight = 640;
            Background = new SolidColorBrush(Color.FromRgb(0x10, 0x13, 0x17));
            WindowStartupLocation = WindowStartupLocation.CenterOwner;
            ResizeMode = ResizeMode.NoResize;

            var scroller = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto, MaxHeight = 600 };
            scroller.Content = _root;
            Content = scroller;
            _root.Children.Add(new TextBlock
            { Text = "📺 Send to a device", Foreground = Brushes.White, FontSize = 18, FontWeight = FontWeights.Bold, Margin = new Thickness(0, 0, 0, 10) });
            _root.Children.Add(_status);
            _root.Children.Add(_list);
            _root.Children.Add(_sentPanel);

            Closed += (s, e) => { _closed = true; StopTimers(); ReleaseLeases(); };
            Loaded += async (s, e) => { await SearchAsync(); };
        }

        /// <summary>Opens the "Send to a device" window for item at posMs (0 for live).</summary>
        public static void Open(Window owner, PlayItem item, long posMs)
        {
            if (item == null) return;
            if (item.LocalPath != null)
            {
                NovaDialog.Info(owner, "Can't send this yet",
                    "A recording on this PC isn't shared to other devices yet — only channels, films and series from your accounts can be sent.");
                return;
            }
            if (string.IsNullOrEmpty(item.Url) || !item.Url.StartsWith("http", StringComparison.OrdinalIgnoreCase))
            {
                NovaDialog.Info(owner, "Can't send this", "This isn't something Nova can send to another device.");
                return;
            }
            var w = new CastWindow(owner, item, posMs);
            w.Show();
        }

        private void ReleaseLeases()
        {
            try { if (_liveLease != null) _liveLease.Dispose(); } catch { }
            try { if (_vodLease != null) _vodLease.Dispose(); } catch { }
        }

        private void StopTimers()
        {
            if (_statusTimer != null) { _statusTimer.Stop(); _statusTimer = null; }
            if (_speedTimer != null) { _speedTimer.Stop(); _speedTimer = null; }
        }

        private Button Row(string text, Action click)
        {
            var b = new Button
            {
                Content = text,
                HorizontalContentAlignment = HorizontalAlignment.Left,
                Padding = new Thickness(12, 9, 12, 9),
                Margin = new Thickness(0, 0, 8, 6),
                Background = new SolidColorBrush(Color.FromRgb(0x1b, 0x22, 0x2c)),
                Foreground = Brushes.White,
                BorderThickness = new Thickness(0),
                Cursor = System.Windows.Input.Cursors.Hand,
            };
            b.Click += (s, e) => click();
            return b;
        }

        private static TextBlock Section(string text)
        {
            return new TextBlock { Text = text, Foreground = Brushes.Gray, FontSize = 12, Margin = new Thickness(0, 8, 0, 4) };
        }

        private async Task SearchAsync()
        {
            var myRound = ++_round;
            _sentPanel.Visibility = Visibility.Collapsed;
            _sentPanel.Children.Clear();
            StopTimers();
            _list.Children.Clear();
            _status.Text = "🔎 Searching for devices on this Wi-Fi…";
            List<NovaCast.Tv> tvs = new List<NovaCast.Tv>();
            List<UpnpCast.Renderer> renderers = new List<UpnpCast.Renderer>();
            try
            {
                var tvsTask = NovaCast.FindTvsAsync();
                var renderersTask = Task.Run(() => UpnpCast.Discover());
                await Task.WhenAll(tvsTask, renderersTask);
                tvs = tvsTask.Result;
                renderers = renderersTask.Result;
            }
            catch { }
            if (_closed || myRound != _round) return;
            _list.Children.Clear();
            if (tvs.Count == 0 && renderers.Count == 0)
            {
                _status.Text = "No devices found. Make sure the TV / phone is open and on this same Wi-Fi.";
            }
            else _status.Text = "Choose a device:";
            if (tvs.Count > 0)
            {
                _list.Children.Add(Section("Nova devices"));
                foreach (var tv in tvs)
                {
                    var t = tv;
                    var label = (t.IsTv ? "📺 " : "📱 ") + t.Name + (t.Paired ? "" : "  (not paired yet)");
                    _list.Children.Add(Row(label, () => Confirm("Send to " + t.Name + "?", () => { var _ = SendToNovaAsync(t); })));
                }
            }
            if (renderers.Count > 0)
            {
                _list.Children.Add(Section("📺 Other TVs on this Wi-Fi (DLNA)"));
                foreach (var r in renderers)
                {
                    var rr = r;
                    _list.Children.Add(Row("📺 " + rr.Name, () => Confirm("Cast to " + rr.Name + "?", () => { var _ = SendToDlnaAsync(rr); })));
                }
            }
            _list.Children.Add(Row("⟳ Search again", () => { var _ = SearchAsync(); }));
            _list.Children.Add(Row("Cancel", Close));
        }

        private void Confirm(string question, Action yes)
        {
            if (NovaDialog.Ask(this, "Send to a device", question, "Yes", "No")) yes();
        }

        private async Task SendToNovaAsync(NovaCast.Tv tv)
        {
            _status.Text = "Sending to " + tv.Name + "…";
            _list.Children.Clear();
            if (!tv.Paired)
            {
                var err = await NovaCast.AskPairAsync(tv);
                if (err != null) { _status.Text = err; await SearchAsync(); return; }
                var code = NovaDialog.AskText(this, "Pairing code", "Type the 4-digit code shown on " + tv.Name + ".", "", false, "Pair", null);
                if (code == null) { await SearchAsync(); return; }
                var perr = await NovaCast.ConfirmPairAsync(tv, code.Trim());
                if (perr != null) { _status.Text = perr; await SearchAsync(); return; }
            }
            var id = _item.Channel != null ? _item.Channel.Key : (_item.LiveKey ?? _item.Url);
            var payload = NovaCast.Payload(_item.Url, _item.Title, _item.IsLive, _item.IsLive ? "live" : _item.Kind, id, _item.AccountId, _posMs, _item.Headers);
            var result = await NovaCast.PlayAsync(tv, payload);
            if (result == "pair") { _status.Text = "Pairing is needed again — try once more."; await SearchAsync(); return; }
            if (result != "ok" && result != "ok-hidden") { _status.Text = result; await SearchAsync(); return; }
            _activeTv = tv;
            ShowSent(result == "ok-hidden" ? "▶ Sent to " + tv.Name + " (open Nova on it if it doesn't come to the front)." : "▶ Sent to " + tv.Name + ".", true);
        }

        private async Task SendToDlnaAsync(UpnpCast.Renderer r)
        {
            _status.Text = "Casting to " + r.Name + "…";
            _list.Children.Clear();
            string url;
            string mime;
            try
            {
                if (_item.IsLive)
                {
                    var key = _item.Channel != null ? _item.Channel.Key : (_item.LiveKey ?? _item.Url);
                    _liveLease = App.Hub.OpenLive(key, _item.Url, _item.Headers, 0, _item.Title);
                    url = App.CastRelay.WrapLive(_liveLease);
                    mime = "video/mp2t";
                }
                else
                {
                    var ext = string.IsNullOrEmpty(_item.Ext) ? "mp4" : _item.Ext;
                    _vodLease = App.Hub.OpenVod(_item.Url, ext, null, false, _item.AccountId, _item.Headers, 1, null);
                    url = App.CastRelay.WrapVod(_vodLease, ext);
                    mime = ext.Equals("mkv", StringComparison.OrdinalIgnoreCase) ? "video/x-matroska" : "video/mp4";
                }
            }
            catch (Exception e) { _status.Text = "Couldn't prepare the video: " + e.Message; await SearchAsync(); return; }
            if (url == null)
            {
                _status.Text = "This PC has no Wi-Fi address — connect it to the same Wi-Fi as the TV.";
                await SearchAsync();
                return;
            }
            var err = await Task.Run(() => UpnpCast.Play(r, url, mime));
            if (err != null) { _status.Text = "The TV refused: " + err; ReleaseLeases(); await SearchAsync(); return; }
            _activeRenderer = r;
            ShowSent("▶ Sent to " + r.Name + ".", false);
        }

        private void ShowSent(string message, bool isNovaDevice)
        {
            _list.Children.Clear();
            _status.Text = message;
            _sentPanel.Children.Clear();
            _sentPanel.Visibility = Visibility.Visible;
            if (isNovaDevice)
            {
                var controls = new WrapPanel();
                controls.Children.Add(Row("⏸ Play / Pause", () => { var _ = NovaCast.ControlAsync(_activeTv, "toggle"); }));
                controls.Children.Add(Row("« 30s", () => { var _ = NovaCast.ControlAsync(_activeTv, "seek:-30000"); }));
                controls.Children.Add(Row("30s »", () => { var _ = NovaCast.ControlAsync(_activeTv, "seek:30000"); }));
                controls.Children.Add(Row("■ Stop", async () => { await NovaCast.ControlAsync(_activeTv, "stop"); Close(); }));
                _sentPanel.Children.Add(controls);
                StartStatusPolling();
            }
            else
            {
                StartSpeedPolling();
            }
            _sentPanel.Children.Add(_speedLine);
            var buttons = new WrapPanel { Margin = new Thickness(0, 10, 0, 0) };
            // "Done" never stops a cast already sent — it only closes this window; the device keeps playing
            // in the background, fed from Nova's own buffer / download either way.
            buttons.Children.Add(Row("Done", Close));
            buttons.Children.Add(Row("⟳ Search again", () => { var _ = SearchAsync(); }));
            buttons.Children.Add(Row("Cancel", Close));
            _sentPanel.Children.Add(buttons);
        }

        private void StartStatusPolling()
        {
            _statusTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
            _statusTimer.Tick += async (s, e) =>
            {
                if (_closed || _activeTv == null) return;
                var o = await NovaCast.StatusAsync(_activeTv);
                if (_closed) return;
                if (o == null) { _speedLine.Text = ""; return; }
                var idle = (bool?)o["idle"] ?? false;
                var rx = (long?)o["rx"]; var tx = (long?)o["tx"];
                var speed = rx.HasValue && tx.HasValue ? "  ·  ⬇ " + Mb(rx.Value) + " ⬆ " + Mb(tx.Value) : "";
                _speedLine.Text = idle ? "Idle on " + _activeTv.Name + speed : "Playing on " + _activeTv.Name + speed;
            };
            _statusTimer.Start();
        }

        private void StartSpeedPolling()
        {
            _speedBaseline = App.CastRelay.BytesSentTotal;
            _speedBaselineAt = DateTime.UtcNow;
            _speedTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
            _speedTimer.Tick += (s, e) =>
            {
                if (_closed) return;
                var now = App.CastRelay.BytesSentTotal;
                var secs = (DateTime.UtcNow - _speedBaselineAt).TotalSeconds;
                if (secs <= 0) return;
                var rate = (now - _speedBaseline) / secs;
                _speedBaseline = now; _speedBaselineAt = DateTime.UtcNow;
                var low = rate < 300 * 1024;
                _speedLine.Text = "⬆ This PC → " + (_activeRenderer != null ? _activeRenderer.Name : "the TV") + ": " + Mb((long)rate) + (low ? " — slow, the picture may stop" : "");
            };
            _speedTimer.Start();
        }

        private static string Mb(long bytesPerSec) { return (bytesPerSec / 1048576.0).ToString("0.0") + " MB/s"; }
    }
}
