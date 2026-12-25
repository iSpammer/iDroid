// SPDX-License-Identifier: GPL-3.0-or-later
// Makes a Live Photo of a still and its clip (an Android motion photo, SendActivity.prepare).
// Photos pairs the two by an identifier that both carry, and shows the still at the time the
// clip's still-image-time track names.
#import <AVFoundation/AVFoundation.h>
#import <ImageIO/ImageIO.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>

static AVMutableMetadataItem *item(NSString *key, id value, CFStringRef type) {
  AVMutableMetadataItem *item = [AVMutableMetadataItem metadataItem];
  item.keySpace = AVMetadataKeySpaceQuickTimeMetadata;
  item.key = key;
  item.value = value;
  item.dataType = (__bridge NSString *)type;
  return item;
}

// The still again, with the identifier. HEIC needs an encoder that may be missing: a JPEG then.
static NSString *writeStill(NSURL *from, NSURL *to, NSString *identifier) {
  CGImageSourceRef source = CGImageSourceCreateWithURL((__bridge CFURLRef)from, NULL);
  if (!source) return nil;
  NSString *own = (__bridge NSString *)CGImageSourceGetType(source), *written = nil;
  size_t index = CGImageSourceGetPrimaryImageIndex(source);
  NSMutableDictionary *properties =
      [CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, index, NULL)) mutableCopy] ?: [NSMutableDictionary dictionary];
  properties[(__bridge NSString *)kCGImagePropertyMakerAppleDictionary] = @{@"17": identifier};
  properties[(__bridge NSString *)kCGImageDestinationLossyCompressionQuality] = @0.95;
  properties[(__bridge NSString *)kCGImageDestinationPreserveGainMap] = @YES;
  for (NSString *type in own ? @[own, UTTypeJPEG.identifier] : @[]) {
    CGImageDestinationRef out = CGImageDestinationCreateWithURL((__bridge CFURLRef)to, (__bridge CFStringRef)type, 1, NULL);
    if (!out) continue;
    CGImageDestinationAddImageFromSource(out, source, index, (__bridge CFDictionaryRef)properties);
    if (CGImageDestinationFinalize(out)) written = type;
    CFRelease(out);
    if (written) break;
  }
  CFRelease(source);
  return written;
}

static NSError *failure(NSString *step, NSError *cause) {
  NSMutableDictionary *info = [@{NSLocalizedDescriptionKey: step} mutableCopy];
  if (cause) info[NSUnderlyingErrorKey] = cause;
  return [NSError errorWithDomain:@"dev.idroid.livephoto" code:0 userInfo:info];
}

// The clip again as a QuickTime movie, its samples as they are. Why not, if that failed.
static NSError *writeClip(NSURL *from, NSURL *to, NSString *identifier) {
  AVURLAsset *asset = [AVURLAsset URLAssetWithURL:from options:nil];
  AVAssetTrack *video = [asset tracksWithMediaType:AVMediaTypeVideo].firstObject;
  AVAssetTrack *audio = [asset tracksWithMediaType:AVMediaTypeAudio].firstObject;
  AVAssetReader *reader = [AVAssetReader assetReaderWithAsset:asset error:nil];
  AVAssetWriter *writer = [AVAssetWriter assetWriterWithURL:to fileType:AVFileTypeQuickTimeMovie error:nil];
  if (!video || !reader || !writer) return failure(video ? @"open" : @"no video track", nil);
  writer.metadata = @[item(@"com.apple.quicktime.content.identifier", identifier, kCMMetadataBaseDataType_UTF8)];

  NSMutableArray<AVAssetReaderTrackOutput *> *outputs = [NSMutableArray array];
  NSMutableArray<AVAssetWriterInput *> *inputs = [NSMutableArray array];
  for (AVAssetTrack *track in audio ? @[video, audio] : @[video]) {
    AVAssetReaderTrackOutput *output = [AVAssetReaderTrackOutput assetReaderTrackOutputWithTrack:track outputSettings:nil];
    AVAssetWriterInput *input = [AVAssetWriterInput assetWriterInputWithMediaType:track.mediaType outputSettings:nil
        sourceFormatHint:(__bridge CMFormatDescriptionRef)track.formatDescriptions.firstObject];
    if (track == video) input.transform = track.preferredTransform;
    if (![reader canAddOutput:output] || ![writer canAddInput:input]) return failure(@"track", writer.error);
    [reader addOutput:output];
    [writer addInput:input];
    [outputs addObject:output];
    [inputs addObject:input];
  }

  static NSString *const stillTime = @"com.apple.quicktime.still-image-time";
  NSDictionary *spec = @{
    (__bridge NSString *)kCMMetadataFormatDescriptionMetadataSpecificationKey_Identifier: [@"mdta/" stringByAppendingString:stillTime],
    (__bridge NSString *)kCMMetadataFormatDescriptionMetadataSpecificationKey_DataType: (__bridge NSString *)kCMMetadataBaseDataType_SInt8,
  };
  CMFormatDescriptionRef format = NULL;
  if (CMMetadataFormatDescriptionCreateWithMetadataSpecifications(kCFAllocatorDefault, kCMMetadataFormatType_Boxed,
                                                                  (__bridge CFArrayRef)@[spec], &format) != noErr) return failure(@"time format", nil);
  AVAssetWriterInput *times = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeMetadata
                                                                 outputSettings:nil sourceFormatHint:format];
  CFRelease(format);
  AVAssetWriterInputMetadataAdaptor *adaptor =
      [AVAssetWriterInputMetadataAdaptor assetWriterInputMetadataAdaptorWithAssetWriterInput:times];
  if (![writer canAddInput:times]) return failure(@"time track", writer.error);
  [writer addInput:times];

  if (![reader startReading] || ![writer startWriting]) return failure(@"start", reader.error ?: writer.error);
  [writer startSessionAtSourceTime:kCMTimeZero];
  CMTimeRange still = CMTimeRangeMake(CMTimeMultiplyByRatio(asset.duration, 1, 2), CMTimeMake(1, 100));
  [adaptor appendTimedMetadataGroup:[[AVTimedMetadataGroup alloc]
      initWithItems:@[item(stillTime, @0, kCMMetadataBaseDataType_SInt8)] timeRange:still]];
  [times markAsFinished];

  dispatch_group_t group = dispatch_group_create();
  for (NSUInteger i = 0; i < inputs.count; i++) {
    AVAssetWriterInput *input = inputs[i];
    AVAssetReaderTrackOutput *output = outputs[i];
    dispatch_group_enter(group);
    __block BOOL finished = NO;
    [input requestMediaDataWhenReadyOnQueue:dispatch_queue_create("dev.idroid.livephoto", NULL) usingBlock:^{
      while (!finished && input.readyForMoreMediaData) {
        CMSampleBufferRef sample = [output copyNextSampleBuffer];
        if (!sample || ![input appendSampleBuffer:sample]) {
          finished = YES;
          [input markAsFinished];
          dispatch_group_leave(group);
        }
        if (sample) CFRelease(sample);
      }
    }];
  }
  // A clip is a few seconds long. One that takes this long will not end.
  if (dispatch_group_wait(group, dispatch_time(DISPATCH_TIME_NOW, 60 * NSEC_PER_SEC)) != 0 ||
      reader.status != AVAssetReaderStatusCompleted) {
    NSError *why = failure(@"copy", writer.error ?: reader.error);
    [reader cancelReading];
    [writer cancelWriting];
    return why;
  }
  dispatch_semaphore_t written = dispatch_semaphore_create(0);
  [writer finishWritingWithCompletionHandler:^{ dispatch_semaphore_signal(written); }];
  dispatch_semaphore_wait(written, DISPATCH_TIME_FOREVER);
  return writer.status == AVAssetWriterStatusCompleted ? nil : failure(@"finish", writer.error);
}

// The type of the still that was written, nil if the two cannot be paired.
NSString *writeLivePhoto(NSURL *photo, NSURL *clip, NSURL *photoOut, NSURL *clipOut, NSError **error) {
  NSString *identifier = NSUUID.UUID.UUIDString;
  NSError *why = writeClip(clip, clipOut, identifier);
  NSString *type = why ? nil : writeStill(photo, photoOut, identifier);
  if (!type) *error = why ?: failure(@"photo", nil);
  return type;
}
