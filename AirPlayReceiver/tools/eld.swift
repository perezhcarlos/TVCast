// eld in.pcm out.eld: 44.1 kHz stereo s16 to AAC-ELD, 480 samples per packet, the sound
// format of AirPlay mirroring. Output: 16-bit big-endian length, then the packet, repeated.
import AudioToolbox
import Foundation

let pcm = [UInt8](try! Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1])))
var src = AudioStreamBasicDescription(mSampleRate: 44100, mFormatID: kAudioFormatLinearPCM,
    mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked, mBytesPerPacket: 4,
    mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 2, mBitsPerChannel: 16, mReserved: 0)
var dst = AudioStreamBasicDescription(mSampleRate: 44100, mFormatID: kAudioFormatMPEG4AAC_ELD,
    mFormatFlags: 0, mBytesPerPacket: 0, mFramesPerPacket: 480, mBytesPerFrame: 0,
    mChannelsPerFrame: 2, mBitsPerChannel: 0, mReserved: 0)
var conv: AudioConverterRef?
func check(_ s: OSStatus, _ what: String) { if s != 0 { print(what, s); exit(1) } }
check(AudioConverterNew(&src, &dst, &conv), "AudioConverterNew")
var rate: UInt32 = 128000
check(AudioConverterSetProperty(conv!, kAudioConverterEncodeBitRate, 4, &rate), "bit rate")

let base = UnsafeMutablePointer<UInt8>.allocate(capacity: pcm.count)
base.update(from: pcm, count: pcm.count)
var at = 0
let feed: AudioConverterComplexInputDataProc = { _, count, list, _, _ in
    let n = min(Int(count.pointee), (pcm.count - at) / 4)
    count.pointee = UInt32(n)
    list.pointee.mNumberBuffers = 1
    list.pointee.mBuffers = AudioBuffer(mNumberChannels: 2, mDataByteSize: UInt32(n * 4), mData: base + at)
    at += n * 4
    return 0
}
var out = Data()
let buf = UnsafeMutablePointer<UInt8>.allocate(capacity: 4096)
while true {
    var list = AudioBufferList(mNumberBuffers: 1,
        mBuffers: AudioBuffer(mNumberChannels: 2, mDataByteSize: 4096, mData: buf))
    var n: UInt32 = 1
    var desc = AudioStreamPacketDescription()
    check(AudioConverterFillComplexBuffer(conv!, feed, nil, &n, &list, &desc), "encode")
    if n == 0 { break }
    let len = Int(list.mBuffers.mDataByteSize)
    out.append(UInt8(len >> 8)); out.append(UInt8(len & 255))
    out.append(buf, count: len)
}
try! out.write(to: URL(fileURLWithPath: CommandLine.arguments[2]))
