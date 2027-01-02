package org.opencast.mediarenderer;

/**
 * Service descriptions (SCPD) for the three services, generated from compact
 * tables so that the actions offered and the actions implemented stay in one place.
 */
final class Scpd {
    private Scpd() {
    }

    /**
     * What we accept. Wildcards for controllers that understand them, plus explicit
     * MIME types because several controllers only cast when they find an exact match.
     */
    static final String SINK_PROTOCOL_INFO = sink(
            "video/*", "audio/*", "image/*",
            "video/mp4", "video/mpeg", "video/mp2t", "video/vnd.dlna.mpeg-tts", "video/mp2p", "video/x-matroska",
            "video/x-mkv", "video/webm", "video/quicktime", "video/x-msvideo", "video/avi", "video/x-flv",
            "video/3gpp", "video/x-ms-wmv", "video/x-m4v", "video/h264", "video/MP2T",
            "application/x-mpegURL", "application/vnd.apple.mpegurl", "application/octet-stream",
            "audio/mpeg", "audio/mp3", "audio/mp4", "audio/x-m4a", "audio/aac", "audio/x-aac", "audio/flac",
            "audio/x-flac", "audio/wav", "audio/x-wav", "audio/ogg", "audio/x-ogg", "audio/L16", "audio/3gpp",
            "audio/x-ms-wma", "audio/vnd.dlna.adts", "audio/x-matroska", "audio/webm",
            "image/jpeg", "image/png", "image/gif", "image/bmp", "image/webp");

    private static String sink(String... mimes) {
        StringBuilder sb = new StringBuilder();
        for (String m : mimes) {
            if (sb.length() > 0) sb.append(',');
            sb.append("http-get:*:").append(m).append(":*");
        }
        return sb.toString();
    }

    private static final class Builder {
        private final StringBuilder actions = new StringBuilder();
        private final StringBuilder vars = new StringBuilder();

        /** args: "in|out Name RelatedStateVariable". */
        Builder action(String name, String... args) {
            actions.append("<action><name>").append(name).append("</name>");
            if (args.length > 0) {
                actions.append("<argumentList>");
                for (String a : args) {
                    String[] f = a.split(" ");
                    actions.append("<argument><name>").append(f[1]).append("</name><direction>").append(f[0])
                            .append("</direction><relatedStateVariable>").append(f[2])
                            .append("</relatedStateVariable></argument>");
                }
                actions.append("</argumentList>");
            }
            actions.append("</action>\n");
            return this;
        }

        /** spec: "Name type" with an optional leading "!" for evented variables; then allowed values. */
        Builder var(String spec, String... allowed) {
            boolean evented = spec.startsWith("!");
            String[] f = (evented ? spec.substring(1) : spec).split(" ");
            vars.append("<stateVariable sendEvents=\"").append(evented ? "yes" : "no").append("\"><name>")
                    .append(f[0]).append("</name><dataType>").append(f[1]).append("</dataType>");
            if (f.length > 3) {
                vars.append("<allowedValueRange><minimum>").append(f[2]).append("</minimum><maximum>").append(f[3])
                        .append("</maximum><step>1</step></allowedValueRange>");
            }
            if (allowed.length > 0) {
                vars.append("<allowedValueList>");
                for (String v : allowed) vars.append("<allowedValue>").append(v).append("</allowedValue>");
                vars.append("</allowedValueList>");
            }
            vars.append("</stateVariable>\n");
            return this;
        }

        String build() {
            return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">\n"
                    + "<specVersion><major>1</major><minor>0</minor></specVersion>\n<actionList>\n" + actions
                    + "</actionList>\n<serviceStateTable>\n" + vars + "</serviceStateTable>\n</scpd>\n";
        }
    }

    private static final String ID = "in InstanceID A_ARG_TYPE_InstanceID";

    static final String AVTRANSPORT = new Builder()
            .action("SetAVTransportURI", ID, "in CurrentURI AVTransportURI",
                    "in CurrentURIMetaData AVTransportURIMetaData")
            .action("SetNextAVTransportURI", ID, "in NextURI NextAVTransportURI",
                    "in NextURIMetaData NextAVTransportURIMetaData")
            .action("GetMediaInfo", ID, "out NrTracks NumberOfTracks", "out MediaDuration CurrentMediaDuration",
                    "out CurrentURI AVTransportURI", "out CurrentURIMetaData AVTransportURIMetaData",
                    "out NextURI NextAVTransportURI", "out NextURIMetaData NextAVTransportURIMetaData",
                    "out PlayMedium PlaybackStorageMedium", "out RecordMedium RecordStorageMedium",
                    "out WriteStatus RecordMediumWriteStatus")
            .action("GetTransportInfo", ID, "out CurrentTransportState TransportState",
                    "out CurrentTransportStatus TransportStatus", "out CurrentSpeed TransportPlaySpeed")
            .action("GetPositionInfo", ID, "out Track CurrentTrack", "out TrackDuration CurrentTrackDuration",
                    "out TrackMetaData CurrentTrackMetaData", "out TrackURI CurrentTrackURI",
                    "out RelTime RelativeTimePosition", "out AbsTime AbsoluteTimePosition",
                    "out RelCount RelativeCounterPosition", "out AbsCount AbsoluteCounterPosition")
            .action("GetDeviceCapabilities", ID, "out PlayMedia PossiblePlaybackStorageMedia",
                    "out RecMedia PossibleRecordStorageMedia", "out RecQualityModes PossibleRecordQualityModes")
            .action("GetTransportSettings", ID, "out PlayMode CurrentPlayMode",
                    "out RecQualityMode CurrentRecordQualityMode")
            .action("GetCurrentTransportActions", ID, "out Actions CurrentTransportActions")
            .action("Stop", ID)
            .action("Play", ID, "in Speed TransportPlaySpeed")
            .action("Pause", ID)
            .action("Seek", ID, "in Unit A_ARG_TYPE_SeekMode", "in Target A_ARG_TYPE_SeekTarget")
            .action("Next", ID)
            .action("Previous", ID)
            .action("SetPlayMode", ID, "in NewPlayMode CurrentPlayMode")
            .var("TransportState string", "STOPPED", "PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK", "NO_MEDIA_PRESENT")
            .var("TransportStatus string", "OK", "ERROR_OCCURRED")
            .var("PlaybackStorageMedium string", "NETWORK", "NONE")
            .var("RecordStorageMedium string", "NOT_IMPLEMENTED")
            .var("PossiblePlaybackStorageMedia string")
            .var("PossibleRecordStorageMedia string")
            .var("CurrentPlayMode string", "NORMAL")
            .var("TransportPlaySpeed string", "1")
            .var("RecordMediumWriteStatus string", "NOT_IMPLEMENTED")
            .var("CurrentRecordQualityMode string", "NOT_IMPLEMENTED")
            .var("PossibleRecordQualityModes string")
            .var("NumberOfTracks ui4 0 1")
            .var("CurrentTrack ui4 0 1")
            .var("CurrentTrackDuration string")
            .var("CurrentMediaDuration string")
            .var("CurrentTrackMetaData string")
            .var("CurrentTrackURI string")
            .var("AVTransportURI string")
            .var("AVTransportURIMetaData string")
            .var("NextAVTransportURI string")
            .var("NextAVTransportURIMetaData string")
            .var("RelativeTimePosition string")
            .var("AbsoluteTimePosition string")
            .var("RelativeCounterPosition i4")
            .var("AbsoluteCounterPosition i4")
            .var("CurrentTransportActions string")
            .var("!LastChange string")
            .var("A_ARG_TYPE_SeekMode string", "REL_TIME", "ABS_TIME", "TRACK_NR")
            .var("A_ARG_TYPE_SeekTarget string")
            .var("A_ARG_TYPE_InstanceID ui4")
            .build();

    static final String RENDERING_CONTROL = new Builder()
            .action("ListPresets", ID, "out CurrentPresetNameList PresetNameList")
            .action("SelectPreset", ID, "in PresetName A_ARG_TYPE_PresetName")
            .action("GetMute", ID, "in Channel A_ARG_TYPE_Channel", "out CurrentMute Mute")
            .action("SetMute", ID, "in Channel A_ARG_TYPE_Channel", "in DesiredMute Mute")
            .action("GetVolume", ID, "in Channel A_ARG_TYPE_Channel", "out CurrentVolume Volume")
            .action("SetVolume", ID, "in Channel A_ARG_TYPE_Channel", "in DesiredVolume Volume")
            .var("PresetNameList string")
            .var("!LastChange string")
            .var("Mute boolean")
            .var("Volume ui2 0 100")
            .var("A_ARG_TYPE_Channel string", "Master")
            .var("A_ARG_TYPE_InstanceID ui4")
            .var("A_ARG_TYPE_PresetName string", "FactoryDefaults")
            .build();

    static final String CONNECTION_MANAGER = new Builder()
            .action("GetProtocolInfo", "out Source SourceProtocolInfo", "out Sink SinkProtocolInfo")
            .action("GetCurrentConnectionIDs", "out ConnectionIDs CurrentConnectionIDs")
            .action("GetCurrentConnectionInfo", "in ConnectionID A_ARG_TYPE_ConnectionID",
                    "out RcsID A_ARG_TYPE_RcsID", "out AVTransportID A_ARG_TYPE_AVTransportID",
                    "out ProtocolInfo A_ARG_TYPE_ProtocolInfo",
                    "out PeerConnectionManager A_ARG_TYPE_ConnectionManager",
                    "out PeerConnectionID A_ARG_TYPE_ConnectionID", "out Direction A_ARG_TYPE_Direction",
                    "out Status A_ARG_TYPE_ConnectionStatus")
            .var("!SourceProtocolInfo string")
            .var("!SinkProtocolInfo string")
            .var("!CurrentConnectionIDs string")
            .var("A_ARG_TYPE_ConnectionStatus string", "OK", "ContentFormatMismatch", "InsufficientBandwidth",
                    "UnreliableChannel", "Unknown")
            .var("A_ARG_TYPE_ConnectionManager string")
            .var("A_ARG_TYPE_Direction string", "Input", "Output")
            .var("A_ARG_TYPE_ProtocolInfo string")
            .var("A_ARG_TYPE_ConnectionID i4")
            .var("A_ARG_TYPE_AVTransportID i4")
            .var("A_ARG_TYPE_RcsID i4")
            .build();
}
