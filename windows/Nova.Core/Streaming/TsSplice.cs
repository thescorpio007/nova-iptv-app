using System;
using System.Collections.Generic;
using System.IO;

namespace Nova.Core.Streaming
{
    /// <summary>
    /// 🔗 Joins a RECONNECTED live stream to what is already stored, with no repeated second.
    ///
    /// When the provider cuts the line (every minute or so on some restreams) and Nova reconnects, the new connection often
    /// starts a little BEFORE where the old one ended, so the same video would be stored (and played) twice. The repeated
    /// part is byte for byte the same video, so: the last packets of the old connection are remembered (as short
    /// fingerprints), the first packets of the new connection are compared with them, and everything up to the exact
    /// packet where the old connection ended is left out. The stored video then continues as if nothing happened.
    ///
    /// When the new connection is not the same bytes (or does not overlap) nothing is left out: Joined says so
    /// (seamless = false) and the new data is stored as before.
    ///
    /// Only whole 188-byte packets are passed on, so what is stored is always aligned.
    /// (Same logic as the Android app's TsSplice.)
    /// </summary>
    public sealed class TsSplice
    {
        public interface IOut
        {
            /// <summary>Whole MPEG-TS packets, in order, to store: len is a multiple of 188.</summary>
            void Packets(byte[] b, int from, int len);

            /// <summary>Once per connection, before its first packets: seamless = the join is exact.</summary>
            void Joined(bool seamless, long droppedBytes, string note);
        }

        /// <summary>Packets remembered from the end of the old connection (about 6 MB).</summary>
        private const int Ring = 32768;
        /// <summary>Give up looking after this many new packets (about 75 KB): the new data does not repeat the old.</summary>
        private const int MaxSearch = 400;

        private enum State { Live, Search, Skip }

        private readonly IOut _out;
        private readonly long[] _ring = new long[Ring];
        private long _seq; // packets passed on so far (ring index = seq % Ring)

        private readonly byte[] _carry = new byte[188];
        private int _carryLen;
        private State _state = State.Live;

        // Search: packets of the new connection waiting for a match
        private readonly MemoryStream _pend = new MemoryStream();
        private readonly long[] _pendHashes = new long[MaxSearch + 16];
        private int _pendCount;
        private Dictionary<long, long> _map;

        // Skip: the new packets still to leave out, and the old-tail packet each one must equal
        private long _skipLeft;
        private long _skipTail;
        private long _skippedPackets;

        public int Joins { get; private set; }
        public int SeamlessJoins { get; private set; }
        public long DroppedTotalBytes { get; private set; }

        public TsSplice(IOut output) { _out = output; }

        /// <summary>A new connection starts (its first byte is a packet start).</summary>
        public void Begin()
        {
            _carryLen = 0;
            _pend.SetLength(0); _pendCount = 0; _map = null; _skipLeft = 0; _skippedPackets = 0;
            if (_seq < 16) // nothing stored yet: nothing to join
            {
                _state = State.Live;
                _out.Joined(false, 0, "first connection");
                return;
            }
            // Fingerprints of the stored tail, to find the packet the new data starts at. Equal packets (stuffing,
            // repeated tables) are ambiguous and never used as the match point.
            var m = new Dictionary<long, long>(Ring * 2);
            var s = Math.Max(0L, _seq - Ring);
            while (s < _seq)
            {
                var h = _ring[(int)(s % Ring)];
                m[h] = m.ContainsKey(h) ? -1L : s;
                s++;
            }
            _map = m;
            _state = State.Search;
        }

        public void Feed(byte[] b, int from, int len)
        {
            var i = from;
            var end = from + len;
            if (_carryLen > 0)
            {
                var take = Math.Min(188 - _carryLen, end - i);
                Buffer.BlockCopy(b, i, _carry, _carryLen, take);
                _carryLen += take; i += take;
                if (_carryLen < 188) return;
                _carryLen = 0;
                One(_carry, 0);
            }
            // Whole packets: straight from the buffer once the join is settled, one by one while it is not.
            while (end - i >= 188)
            {
                if (_state == State.Live)
                {
                    var whole = (end - i) / 188 * 188;
                    var p = i;
                    while (p < i + whole) { _ring[(int)(_seq % Ring)] = Hash(b, p); _seq++; p += 188; }
                    _out.Packets(b, i, whole);
                    i += whole;
                    break;
                }
                One(b, i); i += 188;
            }
            if (i < end) { Buffer.BlockCopy(b, i, _carry, 0, end - i); _carryLen = end - i; }
        }

        /// <summary>The connection ended: packets still waiting for a match are stored as they are.</summary>
        public void End()
        {
            _carryLen = 0;
            if (_state == State.Search) GiveUp("connection ended while looking for the overlap");
        }

        private void One(byte[] b, int at)
        {
            switch (_state)
            {
                case State.Live:
                    _ring[(int)(_seq % Ring)] = Hash(b, at); _seq++;
                    _out.Packets(b, at, 188);
                    break;
                case State.Search:
                    {
                        var h = Hash(b, at);
                        _pend.Write(b, at, 188);
                        _pendHashes[_pendCount++] = h;
                        if (_pendCount >= 8 && TryMatch()) return;
                        if (_pendCount >= MaxSearch) GiveUp("no identical overlap found (" + (_pendCount * 188 / 1024) + " KB checked)");
                        break;
                    }
                case State.Skip:
                    {
                        var h = Hash(b, at);
                        if (h != _ring[(int)(_skipTail % Ring)])
                        {
                            // The new data stops being the same as the old tail: continue from here as it is.
                            FinishJoin(false, "overlap ended early after " + (_skippedPackets * 188 / 1024) + " KB");
                            _ring[(int)(_seq % Ring)] = h; _seq++;
                            _out.Packets(b, at, 188);
                            return;
                        }
                        _skipTail++; _skippedPackets++; _skipLeft--;
                        if (_skipLeft <= 0L) FinishJoin(true, "identical overlap of " + (_skippedPackets * 188 / 1024) + " KB left out");
                        break;
                    }
            }
        }

        /// <summary>Looks for the last 8 pending packets inside the stored tail: unique first packet, 8 equal packets in a row.</summary>
        private bool TryMatch()
        {
            var m = _map;
            if (m == null) return false;
            var j = _pendCount - 8;
            long s;
            if (!m.TryGetValue(_pendHashes[j], out s)) return false;
            if (s < 0) return false;
            var avail = _seq - s; // stored packets from s to the end
            var need = Math.Min(8L, avail);
            if (need < 4) return false;
            for (var k = 0; k < (int)need; k++)
            {
                if (_ring[(int)((s + k) % Ring)] != _pendHashes[j + k]) return false;
            }
            // New packet j equals stored packet s: the old data ended after (seq - 1), i.e. new packet j + (seq - s) - 1.
            var total = (long)j + avail; // new packets to leave out (indexes 0 until total)
            _map = null;
            var have = (long)_pendCount;
            if (have >= total)
            {
                // Already past the old end inside the pending packets: leave out the first [total], store the rest.
                _skippedPackets = total;
                var raw = _pend.ToArray();
                _pend.SetLength(0);
                FinishJoin(true, "identical overlap of " + (total * 188 / 1024) + " KB left out");
                var rest = (int)(have - total);
                if (rest > 0) Pass(raw, (int)(total * 188), rest * 188);
            }
            else
            {
                // Still inside the repeated part: leave out the pending packets, and the rest as they arrive.
                _skippedPackets = have;
                _skipLeft = total - have;
                _skipTail = s + (have - j);
                _pend.SetLength(0);
                _state = State.Skip;
            }
            return true;
        }

        /// <summary>Stores len bytes of whole packets as they are (live state, ring updated).</summary>
        private void Pass(byte[] raw, int from, int len)
        {
            var p = from;
            while (p < from + len) { _ring[(int)(_seq % Ring)] = Hash(raw, p); _seq++; p += 188; }
            _out.Packets(raw, from, len);
        }

        private void GiveUp(string why)
        {
            var raw = _pend.ToArray();
            _pend.SetLength(0); _pendCount = 0; _map = null;
            _state = State.Live;
            Joins++;
            _out.Joined(false, 0, why);
            Pass(raw, 0, raw.Length);
        }

        private void FinishJoin(bool seamless, string note)
        {
            _state = State.Live;
            _map = null;
            Joins++;
            if (seamless) SeamlessJoins++;
            DroppedTotalBytes += _skippedPackets * 188;
            _out.Joined(seamless, _skippedPackets * 188, note);
        }

        /// <summary>FNV-1a 64 of one packet.</summary>
        private static long Hash(byte[] b, int at)
        {
            unchecked
            {
                ulong h = 14695981039346656037UL;
                for (var k = at; k < at + 188; k++) h = (h ^ b[k]) * 1099511628211UL;
                return (long)h;
            }
        }
    }
}
