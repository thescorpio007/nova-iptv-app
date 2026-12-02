using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using Nova.Core.Streaming;

namespace Nova.Core.Tests
{
    /// <summary>Collects what the joiner stores, and what it says about each join.</summary>
    internal sealed class SpliceSink : TsSplice.IOut
    {
        public readonly MemoryStream Data = new MemoryStream();
        public readonly List<string> Notes = new List<string>();
        public bool LastSeamless;
        public long LastDropped;

        public void Packets(byte[] b, int from, int len)
        {
            if (len % 188 != 0) throw new InvalidOperationException("not whole packets");
            Data.Write(b, from, len);
        }

        public void Joined(bool seamless, long droppedBytes, string note)
        {
            LastSeamless = seamless; LastDropped = droppedBytes; Notes.Add(note);
        }
    }

    internal static partial class Program
    {
        /// <summary>Packet number i: starts with 0x47 and carries its own number, so no two packets are equal.</summary>
        private static byte[] SplicePacket(int i)
        {
            var p = new byte[188];
            p[0] = 0x47; p[1] = (byte)(i & 0xFF); p[2] = (byte)((i >> 8) & 0xFF);
            for (var k = 3; k < 188; k++) p[k] = (byte)((i * 31 + k * 7 + (i >> 8) * 13) & 0xFF);
            return p;
        }

        private static byte[] SpliceRange(int from, int count)
        {
            var b = new byte[count * 188];
            for (var i = 0; i < count; i++) Buffer.BlockCopy(SplicePacket(from + i), 0, b, i * 188, 188);
            return b;
        }

        /// <summary>Feeds bytes in awkward chunk sizes (never on packet boundaries).</summary>
        private static void SpliceFeed(TsSplice s, byte[] data, int chunk)
        {
            for (var at = 0; at < data.Length; at += chunk) s.Feed(data, at, Math.Min(chunk, data.Length - at));
        }

        private static void RunSpliceTests()
        {
            Run("Splice: reconnect that repeats the end of the old connection is joined exactly", () =>
            {
                var sink = new SpliceSink();
                var s = new TsSplice(sink);
                s.Begin();
                SpliceFeed(s, SpliceRange(0, 1000), 1000);
                s.End();
                s.Begin();
                SpliceFeed(s, SpliceRange(900, 1100), 777); // starts 100 packets before where the old one ended
                s.End();
                Check(sink.LastSeamless, "joined exactly: " + string.Join(" | ", sink.Notes));
                Eq(100L * 188, sink.LastDropped, "the repeated 100 packets were left out");
                var expected = SpliceRange(0, 2000);
                Check(sink.Data.Length == expected.Length && sink.Data.ToArray().SequenceEqual(expected), "stored video is continuous, nothing repeated (" + sink.Data.Length + " bytes)");
                Eq(1, s.SeamlessJoins, "one exact join counted");
            });

            Run("Splice: reconnect with no overlap is stored as it comes", () =>
            {
                var sink = new SpliceSink();
                var s = new TsSplice(sink);
                s.Begin();
                SpliceFeed(s, SpliceRange(0, 500), 5000);
                s.End();
                s.Begin();
                SpliceFeed(s, SpliceRange(520, 1000), 4096); // 20 packets are missing, nothing repeats
                s.End();
                Check(!sink.LastSeamless, "not an exact join");
                var expected = SpliceRange(0, 500).Concat(SpliceRange(520, 1000)).ToArray();
                Check(sink.Data.ToArray().SequenceEqual(expected), "everything the new connection sent is stored (" + sink.Data.Length + " bytes)");
            });

            Run("Splice: new connection that ends while still looking is stored", () =>
            {
                var sink = new SpliceSink();
                var s = new TsSplice(sink);
                s.Begin();
                SpliceFeed(s, SpliceRange(0, 300), 1880);
                s.End();
                s.Begin();
                SpliceFeed(s, SpliceRange(300, 5), 1880); // a very short connection
                s.End();
                Eq(305 * 188, (int)sink.Data.Length, "short connection kept");
            });

            Run("Splice: the same overlap, one packet at a time", () =>
            {
                var sink = new SpliceSink();
                var s = new TsSplice(sink);
                s.Begin();
                SpliceFeed(s, SpliceRange(0, 600), 188);
                s.End();
                s.Begin();
                SpliceFeed(s, SpliceRange(590, 410), 188); // overlap of 10 packets
                s.End();
                Check(sink.LastSeamless, "joined exactly");
                Check(sink.Data.ToArray().SequenceEqual(SpliceRange(0, 1000)), "continuous");
            });
        }
    }
}
