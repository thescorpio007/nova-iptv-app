using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;

namespace Nova.Core.Streaming
{
    public enum RelayState { Connecting, Playing, Reconnecting, Stopped }

    /// <summary>
    /// Downloads one live channel into rolling files on disk, and lets the player read it from there.
    /// The watchdog reconnects whenever the stream stops, freezes or is refused, for as long as
    /// someone is watching or recording. Oldest files are deleted at the size limit.
    /// A channel that never sends anything is reported once through <see cref="Dead"/> (for auto-skip).
    /// </summary>
    public sealed class LiveRelay : IDisposable
    {
        private const long SegmentSize = 8L * 1024 * 1024;

        private sealed class Segment
        {
            public long Offset;
            public long Length;
            public string Path;
        }

        private readonly object _lock = new object();
        private readonly List<Segment> _segments = new List<Segment>();
        private readonly string _url;
        private readonly Func<string> _userAgent;
        private readonly string _folder;
        private readonly long _maxBytes;
        private readonly int _stallMs;
        private readonly int _deadMs;
        private Thread _thread;
        private volatile bool _stopped;
        private RawResponse _current;
        private FileStream _writer;
        private FileStream _recorder;
        private long _start, _end;
        private DateTime _firstData = DateTime.MinValue;
        private DateTime _began;
        private bool _deadReported;
        private double _bps;
        private long _lastReaderPos = -1;

        // Exact join of a reconnected connection (no repeated second) and the log of reconnects
        private readonly TsSplice _splice;
        private bool _aligned, _passthrough;
        private readonly byte[] _head = new byte[4096];
        private int _headLen;
        private DateTime _connStart = DateTime.MinValue, _prevEnd = DateTime.MinValue;
        private double _prevLasted = -1, _gap = -1;

        // Players reading this channel from Nova's local address, and recording
        private int _readers, _externalReaders;
        private DateTime _lastExternalGone = DateTime.MinValue;
        private bool _recCatchUp;
        private long _recPos, _recFileBytes;
        private int _recPart = 1;
        private string _recBase;

        public string Key { get; private set; }
        /// <summary>Channel name for the report and the 7-day record (the key if not given).</summary>
        public string Title { get; set; }
        /// <summary>Largest size of one recording file in bytes; a new file (part 2, 3…) starts when it is full. 0 = no limit.</summary>
        public long RecordMaxBytes { get; set; }
        /// <summary>Reconnects joined so far / joined exactly (nothing repeated, nothing missing).</summary>
        public int Joins { get { return _splice.Joins; } }
        public int ExactJoins { get { return _splice.SeamlessJoins; } }
        /// <summary>Players reading right now (any), and external programs (VLC…) reading through Nova.</summary>
        public int Readers { get { return Thread.VolatileRead(ref _readers); } }
        public int ExternalReaders { get { return Thread.VolatileRead(ref _externalReaders); } }
        /// <summary>When the last external player stopped reading (MinValue = never).</summary>
        public DateTime LastExternalGone { get { return _lastExternalGone; } }
        /// <summary>Length of the disk buffer in seconds (5 / 10 / 15 min); the size limit stays a safety net. 0 = size only.</summary>
        public int MaxSeconds { get; set; }
        public string Url { get { return _url; } }
        /// <summary>Extra request headers for links from websites (null for your IPTV servers).</summary>
        public Dictionary<string, string> Headers { get; set; }
        public RelayState State { get; private set; }
        /// <summary>Why the stream isn't playing (shown on screen), or null.</summary>
        public string Message { get; private set; }
        /// <summary>Reconnect attempts since the last good data.</summary>
        public int Attempt { get; private set; }
        public bool EverReceived { get { return _firstData != DateTime.MinValue; } }
        public string RecordingPath { get; private set; }
        public DateTime RecordingSince { get; private set; }
        public long RecordedBytes { get; private set; }

        /// <summary>State, message or attempt changed (called on a background thread).</summary>
        public event Action<LiveRelay> Changed;
        /// <summary>The channel never sent any video (called once, on a background thread).</summary>
        public event Action<LiveRelay> Dead;

        public LiveRelay(string key, string url, Func<string> userAgent, string folder, long maxBytes, int stallSeconds, int deadSeconds)
        {
            Key = key;
            _url = url;
            _userAgent = userAgent;
            _folder = folder;
            _maxBytes = Math.Max(SegmentSize * 3, maxBytes);
            _stallMs = Math.Max(3, stallSeconds) * 1000;
            _deadMs = Math.Max(5, deadSeconds) * 1000;
            _splice = new TsSplice(new SpliceOut(this));
        }

        /// <summary>The joiner stores through Append and reports each join.</summary>
        private sealed class SpliceOut : TsSplice.IOut
        {
            private readonly LiveRelay _r;
            public SpliceOut(LiveRelay r) { _r = r; }
            public void Packets(byte[] b, int from, int len) { _r.Append(b, from, len); }
            public void Joined(bool seamless, long droppedBytes, string note) { _r.OnJoined(seamless, droppedBytes, note); }
        }

        private void OnJoined(bool seamless, long droppedBytes, string note)
        {
            if (note == "first connection") return;
            var text = _prevLasted >= 0 ? "previous connection lasted " + Math.Round(_prevLasted) + " s · gap " + Math.Round(_gap) + " s · " : "";
            if (seamless)
            {
                double bps; lock (_lock) bps = _bps;
                var sec = bps > 0 ? droppedBytes / bps : 0;
                text += "✔ joined exactly: " + droppedBytes / 1024 + " KB (≈ " + sec.ToString("0.0", System.Globalization.CultureInfo.InvariantCulture) + " s) repeated video left out";
            }
            else text += "joined as it came: " + note;
            NovaRecord.Reconnect(string.IsNullOrEmpty(Title) ? Key : Title, "live relay · " + text);
        }

        /// <summary>A player (this PC's own address) started / stopped reading the channel.</summary>
        internal void ReaderOpened(bool external, string agent)
        {
            Interlocked.Increment(ref _readers);
            if (external) Interlocked.Increment(ref _externalReaders);
            NovaRecord.Detail("SERVE", (string.IsNullOrEmpty(Title) ? Key : Title) + " player connected" + (external ? " (external)" : "") + " · " + (agent ?? ""));
        }

        internal void ReaderClosed(bool external, double seconds, long bytes)
        {
            Interlocked.Decrement(ref _readers);
            if (external) { Interlocked.Decrement(ref _externalReaders); _lastExternalGone = DateTime.UtcNow; }
            NovaRecord.Detail("SERVE", (string.IsNullOrEmpty(Title) ? Key : Title) + " player" + (external ? " (external)" : "") + " closed after " + Math.Round(seconds) + " s, " + bytes / 1048576 + " MB sent");
        }

        public void Begin()
        {
            Directory.CreateDirectory(_folder);
            _began = DateTime.UtcNow;
            SetState(RelayState.Connecting, null);
            _thread = new Thread(Run) { IsBackground = true, Name = "Nova live " + Key };
            _thread.Start();
        }

        /// <summary>Oldest and newest byte kept on disk (stream offsets).</summary>
        public long Start { get { lock (_lock) return _start; } }
        public long End { get { lock (_lock) return _end; } }

        /// <summary>Average bytes per second of the channel (0 until known).</summary>
        public double BytesPerSecond { get { lock (_lock) return _bps; } }

        /// <summary>Seconds of video since the first byte arrived.</summary>
        public double SecondsReceived
        {
            get { return EverReceived ? (DateTime.UtcNow - _firstData).TotalSeconds : 0; }
        }

        /// <summary>Where the player is reading (for rewind / back to live), or -1.</summary>
        public long ReaderPosition { get { lock (_lock) return _lastReaderPos; } }

        // ------------------------------------------------------------------ download loop

        private void Run()
        {
            var backoff = 1000;
            while (!_stopped)
            {
                var gotData = false;
                FlushHead();
                _splice.End(); // packets of the previous connection still waiting for a match are stored as they are
                _aligned = false; _passthrough = false; _headLen = 0;
                try
                {
                    var resp = HttpPolicy.Open(_url, -1, 12000, _stallMs, Headers);
                    lock (_lock) _current = resp;
                    if (_stopped) { resp.Dispose(); break; }
                    if (resp.Status >= 400)
                    {
                        resp.Dispose();
                        throw new RefusedException(resp.Status);
                    }
                    var buf = new byte[64 * 1024];
                    var rateStart = DateTime.UtcNow;
                    long rateBytes = 0;
                    while (!_stopped)
                    {
                        var n = resp.Body.Read(buf, 0, buf.Length);
                        if (n <= 0) break; // the server ended the stream
                        if (!gotData)
                        {
                            gotData = true;
                            backoff = 1000;
                            if (_firstData == DateTime.MinValue) _firstData = DateTime.UtcNow;
                            _connStart = DateTime.UtcNow;
                            _gap = _prevEnd == DateTime.MinValue ? -1 : (_connStart - _prevEnd).TotalSeconds;
                            Attempt = 0;
                            SetState(RelayState.Playing, null);
                        }
                        Feed(buf, n);
                        rateBytes += n;
                        var secs = (DateTime.UtcNow - rateStart).TotalSeconds;
                        if (secs >= 4)
                        {
                            var rate = rateBytes / secs;
                            lock (_lock) _bps = _bps <= 0 ? rate : _bps * 0.7 + rate * 0.3;
                            rateStart = DateTime.UtcNow;
                            rateBytes = 0;
                        }
                    }
                    resp.Dispose();
                    if (!_stopped) Retry(gotData ? "The stream stopped." : "The channel sent nothing.", ref backoff);
                }
                catch (RefusedException e)
                {
                    if (_stopped) break;
                    Retry("The server refused the channel (HTTP " + e.Status + ")" + (e.Status == 403 || e.Status == 401 || e.Status == 458 ? " — too many connections or VPN off?" : "."), ref backoff);
                }
                catch (Exception e)
                {
                    if (_stopped) break;
                    Retry(Describe(e, gotData), ref backoff);
                }
                finally
                {
                    lock (_lock) _current = null;
                    if (gotData && _connStart != DateTime.MinValue)
                    {
                        _prevEnd = DateTime.UtcNow;
                        _prevLasted = (_prevEnd - _connStart).TotalSeconds;
                    }
                }
            }
            FlushHead();
            SetState(RelayState.Stopped, null);
        }

        /// <summary>
        /// A connection's data: whole packets only, from the first real packet start on, with the part that repeats what is
        /// already stored left out (exact join). Anything that is not MPEG-TS is stored as it comes.
        /// </summary>
        private void Feed(byte[] buf, int n)
        {
            if (_passthrough) { Append(buf, 0, n); return; }
            if (_aligned) { _splice.Feed(buf, 0, n); return; }
            var take = Math.Min(n, _head.Length - _headLen);
            Buffer.BlockCopy(buf, 0, _head, _headLen, take);
            _headLen += take;
            var start = -1;
            for (var i = 0; i + 376 < _headLen; i++)
                if (_head[i] == 0x47 && _head[i + 188] == 0x47 && _head[i + 376] == 0x47) { start = i; break; }
            if (start >= 0)
            {
                _aligned = true;
                _splice.Begin();
                _splice.Feed(_head, start, _headLen - start);
                _headLen = 0;
                if (take < n) _splice.Feed(buf, take, n - take);
                return;
            }
            if (_headLen >= _head.Length)
            {
                // Not MPEG-TS (a playlist, another container): stored as it comes.
                _passthrough = true;
                Append(_head, 0, _headLen); _headLen = 0;
                if (take < n) Append(buf, take, n - take);
            }
        }

        /// <summary>A connection that ended before its first packet start was found: what it sent is stored as it is.</summary>
        private void FlushHead()
        {
            if (!_aligned && !_passthrough && _headLen > 0) { Append(_head, 0, _headLen); }
            _headLen = 0;
        }

        /// <summary>A short reason for the screen.</summary>
        internal static string Describe(Exception e, bool hadData)
        {
            for (var x = e; x != null; x = x.InnerException)
            {
                var se = x as System.Net.Sockets.SocketException;
                if (se == null) continue;
                if (se.SocketErrorCode == System.Net.Sockets.SocketError.TimedOut)
                    return hadData ? "The stream froze." : "The server did not answer.";
                if (se.SocketErrorCode == System.Net.Sockets.SocketError.HostNotFound ||
                    se.SocketErrorCode == System.Net.Sockets.SocketError.NetworkUnreachable ||
                    se.SocketErrorCode == System.Net.Sockets.SocketError.ConnectionRefused)
                    return "No connection to the server — VPN or internet off?";
                return "Connection lost.";
            }
            if (e.Message.IndexOf("timed out", StringComparison.OrdinalIgnoreCase) >= 0) return "The server did not answer.";
            return "Connection lost.";
        }

        private sealed class RefusedException : Exception
        {
            public readonly int Status;
            public RefusedException(int status) : base("HTTP " + status) { Status = status; }
        }

        private void Retry(string why, ref int backoff)
        {
            Attempt++;
            SetState(RelayState.Reconnecting, why);
            if (!EverReceived && !_deadReported && (DateTime.UtcNow - _began).TotalMilliseconds >= _deadMs)
            {
                _deadReported = true;
                var d = Dead;
                if (d != null) try { d(this); } catch { }
            }
            // Wait 1 s, 2 s, 4 s … up to 30 s between attempts (stops at once when closed).
            var until = DateTime.UtcNow.AddMilliseconds(backoff);
            while (!_stopped && DateTime.UtcNow < until)
            {
                Thread.Sleep(100);
                if (!EverReceived && !_deadReported && (DateTime.UtcNow - _began).TotalMilliseconds >= _deadMs)
                {
                    _deadReported = true;
                    var d = Dead;
                    if (d != null) try { d(this); } catch { }
                }
            }
            backoff = Math.Min(30000, backoff * 2);
            if (!_stopped) SetState(RelayState.Reconnecting, why);
        }

        private void SetState(RelayState s, string message)
        {
            State = s;
            Message = message;
            var h = Changed;
            if (h != null) try { h(this); } catch { }
        }

        private void Append(byte[] buf, int from, int n)
        {
            lock (_lock)
            {
                var off = 0;
                while (off < n)
                {
                    var seg = _segments.Count > 0 ? _segments[_segments.Count - 1] : null;
                    if (seg == null || seg.Length >= SegmentSize)
                    {
                        if (_writer != null) { _writer.Flush(); _writer.Dispose(); }
                        seg = new Segment { Offset = _end, Path = Path.Combine(_folder, "seg" + _segments.Count.ToString("D6") + "_" + _end + ".ts") };
                        _writer = new FileStream(seg.Path, FileMode.Create, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete, 64 * 1024);
                        _segments.Add(seg);
                    }
                    var take = (int)Math.Min(n - off, SegmentSize - seg.Length);
                    _writer.Write(buf, from + off, take);
                    seg.Length += take;
                    _end += take;
                    off += take;
                }
                _writer.Flush();
                if (_recorder != null && !_recCatchUp)
                {
                    try { WriteRec(buf, from, n); }
                    catch { StopRecordingLocked(); }
                }
                // Length limit (minutes, by the channel's speed) and size limit: drop the oldest files (never the one being written).
                var limit = _maxBytes;
                if (MaxSeconds > 0 && _bps > 0) limit = Math.Min(limit, Math.Max(SegmentSize * 3, (long)(_bps * MaxSeconds)));
                while (_end - _start > limit && _segments.Count > 1)
                {
                    var old = _segments[0];
                    _segments.RemoveAt(0);
                    _start = _segments[0].Offset;
                    try { File.Delete(old.Path); } catch { }
                }
                Monitor.PulseAll(_lock);
            }
        }

        // ------------------------------------------------------------------ reading

        /// <summary>
        /// Where a new reader should start: cushionSeconds behind live (or the oldest byte kept),
        /// on an MPEG-TS packet boundary.
        /// </summary>
        public long LiveStartOffset(int cushionSeconds)
        {
            long start, end; double bps;
            lock (_lock) { start = _start; end = _end; bps = _bps; }
            var back = bps > 0 ? (long)(bps * cushionSeconds) : end - start;
            return AlignTs(Math.Max(start, end - back));
        }

        /// <summary>Waits until the first cushionSeconds of video arrived (or the wait limit passed).</summary>
        public bool WaitForCushion(int cushionSeconds, int maxWaitMs, Func<bool> cancelled)
        {
            var until = DateTime.UtcNow.AddMilliseconds(maxWaitMs);
            while (!_stopped && !cancelled() && DateTime.UtcNow < until)
            {
                if (EverReceived && (DateTime.UtcNow - _firstData).TotalSeconds >= cushionSeconds) return true;
                Thread.Sleep(100);
            }
            return EverReceived;
        }

        /// <summary>Moves an offset forward to the next MPEG-TS packet start (0x47 every 188 bytes).</summary>
        public long AlignTs(long offset)
        {
            var buf = new byte[188 * 4];
            var got = ReadAt(offset, buf, 0, buf.Length);
            for (int i = 0; i + 376 < got; i++)
                if (buf[i] == 0x47 && buf[i + 188] == 0x47 && buf[i + 376] == 0x47) return offset + i;
            return offset;
        }

        /// <summary>
        /// Reads at pos without waiting; returns bytes read (0 = nothing yet).
        /// If pos was already deleted (too far behind), pos moves to the oldest byte kept.
        /// </summary>
        public int ReadAt(long pos, byte[] buf, int offset, int count)
        {
            Segment seg;
            lock (_lock)
            {
                if (pos < _start || pos >= _end) return 0;
                seg = null;
                foreach (var s in _segments)
                    if (pos >= s.Offset && pos < s.Offset + s.Length) { seg = s; break; }
                if (seg == null) return 0;
                count = (int)Math.Min(count, seg.Offset + seg.Length - pos);
            }
            try
            {
                using (var fs = new FileStream(seg.Path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete))
                {
                    fs.Position = pos - seg.Offset;
                    var total = 0;
                    while (total < count)
                    {
                        var n = fs.Read(buf, offset + total, count - total);
                        if (n <= 0) break;
                        total += n;
                    }
                    return total;
                }
            }
            catch (IOException) { return 0; }
            catch (UnauthorizedAccessException) { return 0; }
        }

        /// <summary>
        /// Reads at pos, waiting for new data. Returns 0 only when the relay was stopped or the reader gave up.
        /// pos is moved forward past what was read (and to the oldest byte if it fell behind).
        /// </summary>
        public int Read(ref long pos, byte[] buf, int offset, int count, Func<bool> cancelled)
        {
            while (!_stopped && !cancelled())
            {
                lock (_lock)
                {
                    if (pos < _start) pos = _start; // fell behind the size limit
                    if (pos >= _end)
                    {
                        Monitor.Wait(_lock, 500);
                        continue;
                    }
                }
                var n = ReadAt(pos, buf, offset, count);
                if (n > 0)
                {
                    pos += n;
                    lock (_lock) _lastReaderPos = pos;
                    return n;
                }
                Thread.Sleep(20);
            }
            return 0;
        }

        // ------------------------------------------------------------------ recording

        /// <summary>
        /// Starts saving the channel to path (.ts). Uses the same connection. fromOffset = a stream offset inside the disk buffer
        /// to start from (the video already saved is copied first, then the recording follows live); -1 = from now on.
        /// </summary>
        public void StartRecording(string path, long fromOffset = -1)
        {
            var catchUp = false;
            lock (_lock)
            {
                if (_recorder != null) return;
                Directory.CreateDirectory(Path.GetDirectoryName(path));
                _recorder = new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.Read, 256 * 1024);
                RecordingPath = path;
                _recBase = path; _recPart = 1; _recFileBytes = 0;
                RecordingSince = DateTime.Now;
                RecordedBytes = 0;
                if (fromOffset >= 0 && fromOffset < _end)
                {
                    _recCatchUp = true; catchUp = true;
                    _recPos = Math.Max(_start, fromOffset);
                }
            }
            NovaRecord.Event("RECORD", (string.IsNullOrEmpty(Title) ? Key : Title) + " recording started" + (catchUp ? " from the saved video" : "") + " → " + path);
            if (catchUp) new Thread(CatchUp) { IsBackground = true, Name = "Nova rec catch-up" }.Start();
            var h = Changed; if (h != null) try { h(this); } catch { }
        }

        /// <summary>Copies the video already on disk into the recording, until it meets the live data.</summary>
        private void CatchUp()
        {
            var buf = new byte[188 * 1024];
            long first;
            lock (_lock) first = _recPos;
            first = AlignTs(first); // reads the file outside the lock; the buffer is only appended to
            lock (_lock) _recPos = first;
            while (!_stopped)
            {
                long pos;
                lock (_lock)
                {
                    if (_recorder == null || _recPos >= _end) { _recCatchUp = false; return; }
                    if (_recPos < _start) _recPos = _start;
                    pos = _recPos;
                }
                var n = ReadAt(pos, buf, 0, buf.Length);
                if (n <= 0) { Thread.Sleep(20); continue; }
                lock (_lock)
                {
                    if (_recorder == null) { _recCatchUp = false; return; }
                    try { WriteRec(buf, 0, n); }
                    catch { StopRecordingLocked(); _recCatchUp = false; return; }
                    _recPos = pos + n;
                    if (_recPos >= _end) { _recCatchUp = false; return; }
                }
            }
            lock (_lock) _recCatchUp = false;
        }

        /// <summary>Writes to the recording; a new file (part 2, 3…) starts at a packet boundary when the size limit is reached.</summary>
        private void WriteRec(byte[] b, int off, int n)
        {
            while (n > 0)
            {
                if (RecordMaxBytes > 0 && _recFileBytes >= RecordMaxBytes)
                {
                    var toBoundary = (int)((188 - _recFileBytes % 188) % 188);
                    if (toBoundary > 0)
                    {
                        var t = Math.Min(toBoundary, n);
                        _recorder.Write(b, off, t);
                        _recFileBytes += t; RecordedBytes += t; off += t; n -= t;
                        if (n == 0) return;
                    }
                    RollRecording();
                }
                var room = RecordMaxBytes > 0 ? (int)Math.Min(n, Math.Max(1L, RecordMaxBytes - _recFileBytes)) : n;
                _recorder.Write(b, off, room);
                _recFileBytes += room; RecordedBytes += room; off += room; n -= room;
            }
        }

        private void RollRecording()
        {
            try { _recorder.Flush(); _recorder.Dispose(); } catch { }
            _recPart++;
            var dir = Path.GetDirectoryName(_recBase);
            var next = Path.Combine(dir, Path.GetFileNameWithoutExtension(_recBase) + " part " + _recPart + Path.GetExtension(_recBase));
            _recorder = new FileStream(next, FileMode.Create, FileAccess.Write, FileShare.Read, 256 * 1024);
            _recFileBytes = 0;
            NovaRecord.Event("RECORD", (string.IsNullOrEmpty(Title) ? Key : Title) + " recording file full: part " + _recPart + " → " + next);
        }

        public void StopRecording()
        {
            lock (_lock) StopRecordingLocked();
            var h = Changed; if (h != null) try { h(this); } catch { }
        }

        private void StopRecordingLocked()
        {
            if (_recorder == null) return;
            try { _recorder.Flush(); _recorder.Dispose(); } catch { }
            _recorder = null;
            _recCatchUp = false;
            RecordingPath = null;
        }

        public bool IsRecording { get { lock (_lock) return _recorder != null; } }

        // ------------------------------------------------------------------ stop

        /// <summary>Stops downloading, closes the connection at once and deletes the buffer files.</summary>
        public void Dispose()
        {
            if (_stopped) return;
            _stopped = true;
            RawResponse cur;
            lock (_lock)
            {
                cur = _current;
                Monitor.PulseAll(_lock);
            }
            if (cur != null) cur.Dispose(); // closes the socket: the provider sees the connection end
            if (_thread != null) _thread.Join(3000);
            lock (_lock)
            {
                StopRecordingLocked();
                if (_writer != null) { try { _writer.Dispose(); } catch { } _writer = null; }
                foreach (var s in _segments) { try { File.Delete(s.Path); } catch { } }
                _segments.Clear();
            }
            try { Directory.Delete(_folder, true); } catch { }
        }

        public bool IsStopped { get { return _stopped; } }
    }
}
