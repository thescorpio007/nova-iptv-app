using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Security;
using System.Text;
using System.Xml.Linq;

namespace Nova.Core.Streaming
{
    /// <summary>
    /// A DLNA / UPnP "control point": finds renderers (smart TVs, AirReceiver, BubbleUPnP, most set-top boxes)
    /// on the Wi-Fi by SSDP and tells one to open and play an address, the same way any DLNA-cast app does
    /// (there's no Nova running on the TV to ask first, so it just plays).
    /// </summary>
    public static class UpnpCast
    {
        public sealed class Renderer
        {
            public string Name;
            public string ControlUrl;
            public string Location;
            public override string ToString() { return Name; }
        }

        /// <summary>Looks for DLNA renderers on the Wi-Fi for a few seconds.</summary>
        public static List<Renderer> Discover(int waitMs = 2500)
        {
            var locations = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            try
            {
                using (var udp = new UdpClient(AddressFamily.InterNetwork))
                {
                    udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                    udp.Client.ReceiveTimeout = 400;
                    var req = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:service:AVTransport:1\r\n\r\n";
                    var bytes = Encoding.ASCII.GetBytes(req);
                    var ep = new IPEndPoint(IPAddress.Parse("239.255.255.250"), 1900);
                    udp.Send(bytes, bytes.Length, ep);
                    udp.Send(bytes, bytes.Length, ep);
                    var until = DateTime.UtcNow.AddMilliseconds(waitMs);
                    while (DateTime.UtcNow < until)
                    {
                        try
                        {
                            var from = new IPEndPoint(IPAddress.Any, 0);
                            var data = udp.Receive(ref from);
                            var text = Encoding.ASCII.GetString(data);
                            var loc = HeaderLine(text, "LOCATION");
                            if (!string.IsNullOrEmpty(loc)) locations.Add(loc);
                        }
                        catch (SocketException) { }
                    }
                }
            }
            catch { }
            var found = new List<Renderer>();
            foreach (var loc in locations)
            {
                var r = Describe(loc);
                if (r != null) found.Add(r);
            }
            return found;
        }

        private static string HeaderLine(string text, string name)
        {
            foreach (var raw in text.Split('\n'))
            {
                var t = raw.Trim();
                if (t.StartsWith(name + ":", StringComparison.OrdinalIgnoreCase)) return t.Substring(name.Length + 1).Trim();
            }
            return null;
        }

        /// <summary>Downloads the device description XML and finds its AVTransport control URL.</summary>
        private static Renderer Describe(string location)
        {
            try
            {
                var xml = HttpPolicy.ReadText(location, null);
                var doc = XDocument.Parse(xml);
                XNamespace ns = "urn:schemas-upnp-org:device-1-0";
                var dev = doc.Descendants(ns + "device").FirstOrDefault();
                if (dev == null) return null;
                var name = (string)dev.Element(ns + "friendlyName");
                if (string.IsNullOrWhiteSpace(name)) name = "TV";
                var svc = dev.Descendants(ns + "service")
                    .FirstOrDefault(sv => ((string)sv.Element(ns + "serviceType") ?? "").IndexOf("AVTransport", StringComparison.OrdinalIgnoreCase) >= 0);
                if (svc == null) return null;
                var controlPath = (string)svc.Element(ns + "controlURL");
                if (string.IsNullOrEmpty(controlPath)) return null;
                var baseUri = new Uri(location);
                var controlUrl = new Uri(baseUri, controlPath).AbsoluteUri;
                return new Renderer { Name = name, ControlUrl = controlUrl, Location = location };
            }
            catch { return null; }
        }

        /// <summary>Tells the renderer to open and play url. Returns null on success, else what went wrong.</summary>
        public static string Play(Renderer r, string url, string mime)
        {
            try
            {
                var didl = "&lt;DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"&gt;" +
                    "&lt;item id=\"0\" parentID=\"0\" restricted=\"1\"&gt;&lt;dc:title&gt;Nova&lt;/dc:title&gt;&lt;upnp:class&gt;object.item.videoItem&lt;/upnp:class&gt;" +
                    "&lt;res protocolInfo=\"http-get:*:" + mime + ":*\"&gt;" + SecurityElement.Escape(url) + "&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;";
                var setArgs = "<CurrentURI>" + SecurityElement.Escape(url) + "</CurrentURI><CurrentURIMetaData>" + didl + "</CurrentURIMetaData>";
                var err = Call(r.ControlUrl, "SetAVTransportURI", Soap("SetAVTransportURI", setArgs));
                if (err != null) return err;
                return Call(r.ControlUrl, "Play", Soap("Play", "<Speed>1</Speed>"));
            }
            catch (Exception e) { return e.Message; }
        }

        public static string Stop(Renderer r)
        {
            try { return Call(r.ControlUrl, "Stop", Soap("Stop", "")); }
            catch (Exception e) { return e.Message; }
        }

        private static string Soap(string action, string argsXml)
        {
            return "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:" + action + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID>" + argsXml + "</u:" + action + "></s:Body></s:Envelope>";
        }

        private static string Call(string controlUrl, string action, string body)
        {
            try
            {
                var req = (HttpWebRequest)WebRequest.Create(controlUrl);
                req.Method = "POST";
                req.ContentType = "text/xml; charset=\"utf-8\"";
                req.Headers.Add("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#" + action + "\"");
                req.Timeout = 8000;
                var bytes = Encoding.UTF8.GetBytes(body);
                req.ContentLength = bytes.Length;
                using (var s = req.GetRequestStream()) s.Write(bytes, 0, bytes.Length);
                using (req.GetResponse()) { return null; }
            }
            catch (WebException we)
            {
                var hr = we.Response as HttpWebResponse;
                if (hr != null)
                {
                    try
                    {
                        using (var sr = new StreamReader(hr.GetResponseStream()))
                        {
                            var t = sr.ReadToEnd();
                            return "The TV refused (" + (int)hr.StatusCode + "): " + (t.Length > 160 ? t.Substring(0, 160) : t);
                        }
                    }
                    catch { return "The TV refused (" + (int)hr.StatusCode + ")."; }
                }
                return we.Message;
            }
        }
    }
}
