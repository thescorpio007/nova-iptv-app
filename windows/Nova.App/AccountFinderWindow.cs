using System;
using System.Collections.Generic;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using Nova.Core;

namespace Nova.App
{
    /// <summary>
    /// 🔎 Find my account: paste a link, a shared message, or a whole Wireshark / PCAPdroid capture dumped as
    /// text — Nova pulls out every Xtream-shaped address it can find, tests each one, and lets you add the
    /// ones that work. Built in code (no XAML), the same way CastWindow is.
    /// </summary>
    public sealed class AccountFinderWindow : Window
    {
        private readonly TextBox _paste = new TextBox
        {
            AcceptsReturn = true, TextWrapping = TextWrapping.Wrap, Height = 160,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            Background = new SolidColorBrush(Color.FromRgb(0x0b, 0x12, 0x20)), Foreground = Brushes.White,
            Padding = new Thickness(8), BorderThickness = new Thickness(1),
        };
        private readonly TextBlock _status = new TextBlock { Foreground = Brushes.White, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 10, 0, 10) };
        private readonly StackPanel _results = new StackPanel();
        private readonly XtreamApi _api;
        private bool _closed;

        private AccountFinderWindow(Window owner)
        {
            _api = new XtreamApi(() => App.Store.Settings.UserAgent);
            Owner = owner;
            Title = "Find my account";
            Width = 560;
            SizeToContent = SizeToContent.Height;
            MaxHeight = 680;
            Background = new SolidColorBrush(Color.FromRgb(0x10, 0x13, 0x17));
            WindowStartupLocation = WindowStartupLocation.CenterOwner;
            ResizeMode = ResizeMode.NoResize;
            Closed += (s, e) => _closed = true;

            var root = new StackPanel { Margin = new Thickness(18) };
            var scroller = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto, MaxHeight = 640 };
            scroller.Content = root;
            Content = scroller;

            root.Children.Add(new TextBlock
            { Text = "🔎 Find my account", Foreground = Brushes.White, FontSize = 18, FontWeight = FontWeights.Bold, Margin = new Thickness(0, 0, 0, 10) });
            root.Children.Add(new TextBlock
            {
                Text = "Paste a link, a message, or a whole Wireshark / PCAPdroid capture saved as text. Nova looks for every server + username + password it can find in it.",
                Foreground = Brushes.LightGray, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 10),
            });
            root.Children.Add(_paste);

            var findBtn = new Button
            {
                Content = "🔎 Find account", Padding = new Thickness(14, 8, 14, 8), Margin = new Thickness(0, 10, 0, 0),
                HorizontalAlignment = HorizontalAlignment.Left,
            };
            findBtn.Click += (s, e) => { var _ = RunAsync(); };
            root.Children.Add(findBtn);
            root.Children.Add(_status);
            root.Children.Add(_results);
        }

        public static void Open(Window owner)
        {
            new AccountFinderWindow(owner).Show();
        }

        private async Task RunAsync()
        {
            _results.Children.Clear();
            var text = _paste.Text;
            var candidates = AccountFinder.Find(text);
            if (candidates.Count == 0)
            {
                _status.Text = "No account found in this text (looked for server + username + password together).";
                return;
            }
            _status.Text = "Testing " + candidates.Count + " candidate" + (candidates.Count == 1 ? "" : "s") + "…";
            foreach (var c in candidates)
            {
                var row = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 4, 0, 4) };
                var line = new TextBlock { Text = c.Server + "  ·  " + c.Username, Foreground = Brushes.White, Width = 340, TextTrimming = TextTrimming.CharacterEllipsis };
                var state = new TextBlock { Text = "…", Foreground = Brushes.Gray, Width = 140 };
                row.Children.Add(line);
                row.Children.Add(state);
                _results.Children.Add(row);
                var cand = c;
                var st = state;
                var rw = row;
                using (var cts = new CancellationTokenSource(TimeSpan.FromSeconds(12)))
                {
                    var r = await AccountFinder.TestAsync(_api, cand, cts.Token);
                    if (_closed) return;
                    st.Text = r.Item2;
                    st.Foreground = r.Item1 ? new SolidColorBrush(Color.FromRgb(0x5f, 0xf2, 0xd6)) : new SolidColorBrush(Color.FromRgb(0xff, 0xb4, 0xa8));
                    if (r.Item1)
                    {
                        var add = new Button { Content = "➕ Add", Padding = new Thickness(8, 3, 8, 3), Margin = new Thickness(8, 0, 0, 0) };
                        add.Click += (s2, e2) =>
                        {
                            var account = new Account { Server = XtreamApi.NormalizeServer(cand.Server), Username = cand.Username, Password = cand.Password };
                            App.Store.SaveAccount(account);
                            add.Content = "✓ Added";
                            add.IsEnabled = false;
                        };
                        rw.Children.Add(add);
                    }
                }
            }
            _status.Text = "Done.";
        }
    }
}
