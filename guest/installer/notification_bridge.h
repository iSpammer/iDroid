// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// Android's notifications in iOS's Notification Center (NotificationBridge.java). The app writes
// each to kAndroidNotifications as a JSON file named by a UUID and sends 'P'; they are posted
// here as iDroid Assistant's, whose permission to notify iOS asks the user for the first time.
#import <Foundation/Foundation.h>
#import <UserNotifications/UserNotifications.h>
#include <dlfcn.h>

static NSString* const kAndroidNotifications = @"/private/var/idroid/android-notifications";
static NSString* const kNotificationApp = @"dev.idroid.install";

@interface UNUserNotificationCenter (IDroidPrivate)
- (instancetype)initWithBundleIdentifier:(NSString*)identifier;
@end

static NSString* notificationText(NSDictionary* message, NSString* key) {
  id value = message[key];
  return [value isKindOfClass:NSString.class] ? value : @"";
}

// The messages waiting, by their identifiers. Their files are gone once read.
static NSDictionary<NSString*, NSDictionary*>* takeAndroidNotifications(void) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSMutableDictionary* messages = [NSMutableDictionary dictionary];
  for (NSString* name in [fm contentsOfDirectoryAtPath:kAndroidNotifications error:nil]) {
    if (![[NSUUID alloc] initWithUUIDString:name]) continue;  // one still being written
    NSString* path = [kAndroidNotifications stringByAppendingPathComponent:name];
    NSData* data = [NSData dataWithContentsOfFile:path];
    [fm removeItemAtPath:path error:nil];
    id message = data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
    if ([message isKindOfClass:NSDictionary.class]) messages[name] = message;
  }
  return messages;
}

static void postAndroidNotifications(BOOL assistantInstalled) {
  NSDictionary<NSString*, NSDictionary*>* messages = takeAndroidNotifications();
  if (!messages.count) return;
  if (!assistantInstalled) {
    NSLog(@"Android notifications need iDroid Assistant installed");
    return;
  }
  dlopen("/System/Library/Frameworks/UserNotifications.framework/UserNotifications", RTLD_LAZY);
  Class centerClass = NSClassFromString(@"UNUserNotificationCenter");
  if (![centerClass instancesRespondToSelector:@selector(initWithBundleIdentifier:)]) {
    NSLog(@"no notification center for another app in this iOS");
    return;
  }
  static UNUserNotificationCenter* center;
  if (!center) center = [[centerClass alloc] initWithBundleIdentifier:kNotificationApp];
  UNUserNotificationCenter* to = center;
  [to requestAuthorizationWithOptions:UNAuthorizationOptionAlert | UNAuthorizationOptionSound
                    completionHandler:^(BOOL granted, NSError* error) {
    if (!granted) {
      NSLog(@"iDroid Assistant may not notify: %@", error);
      return;
    }
    for (NSString* identifier in messages) {
      NSDictionary* message = messages[identifier];
      if ([message[@"remove"] isEqual:@YES]) {
        [to removeDeliveredNotificationsWithIdentifiers:@[identifier]];
        continue;
      }
      UNMutableNotificationContent* content = [NSClassFromString(@"UNMutableNotificationContent") new];
      content.title = notificationText(message, @"title");
      content.subtitle = notificationText(message, @"app");
      content.body = notificationText(message, @"body");
      content.threadIdentifier = content.subtitle;
      if (![message[@"quiet"] isEqual:@YES])
        content.sound = [NSClassFromString(@"UNNotificationSound") defaultSound];
      UNNotificationRequest* request = [NSClassFromString(@"UNNotificationRequest")
          requestWithIdentifier:identifier content:content trigger:nil];
      [to addNotificationRequest:request withCompletionHandler:^(NSError* failure) {
        if (failure) NSLog(@"Android notification not posted: %@", failure);
      }];
    }
  }];
}
