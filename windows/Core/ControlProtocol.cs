using System;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace AudioBridge.Core;

/// <summary>
/// Control messages exchanged between the two devices over Bluetooth SPP.
/// Newline-delimited JSON. Keep this class identical in spirit on both platforms.
/// </summary>
public sealed class ControlMessage
{
    [JsonPropertyName("type")] public string Type { get; set; } = "";
    [JsonPropertyName("deviceName")] public string DeviceName { get; set; } = "";
    [JsonPropertyName("deviceType")] public string DeviceType { get; set; } = ""; // "windows" | "android"
    [JsonPropertyName("role")] public string Role { get; set; } = "";              // "host" | "client"
    [JsonPropertyName("udpPort")] public int UdpPort { get; set; }
    [JsonPropertyName("ip")] public string IpAddress { get; set; } = "";
    [JsonPropertyName("timestamp")] public long Timestamp { get; set; }
    [JsonPropertyName("latencyMs")] public double LatencyMs { get; set; }

    public static class Types
    {
        public const string Hello = "HELLO";
        public const string SetRole = "SET_ROLE";
        public const string AudioStart = "AUDIO_START";
        public const string AudioStop = "AUDIO_STOP";
        public const string Ping = "PING";
        public const string Pong = "PONG";
        public const string Status = "STATUS";
        public const string Bye = "BYE";
    }

    private static readonly JsonSerializerOptions Options = new()
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull
    };

    public string ToJson() => JsonSerializer.Serialize(this, Options);

    public static ControlMessage? FromJson(string json)
    {
        try { return JsonSerializer.Deserialize<ControlMessage>(json, Options); }
        catch { return null; }
    }

    public static ControlMessage Hello(string name, string deviceType, string role, int udpPort, string ip)
        => new() { Type = Types.Hello, DeviceName = name, DeviceType = deviceType, Role = role, UdpPort = udpPort, IpAddress = ip, Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() };

    public static ControlMessage AudioStart() => new() { Type = Types.AudioStart, Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() };
    public static ControlMessage AudioStop() => new() { Type = Types.AudioStop, Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() };
    public static ControlMessage Ping(long ts) => new() { Type = Types.Ping, Timestamp = ts };
    public static ControlMessage Pong(long ts, double latencyMs) => new() { Type = Types.Pong, Timestamp = ts, LatencyMs = latencyMs };
    public static ControlMessage Bye() => new() { Type = Types.Bye };
}
