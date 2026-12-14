#import <Foundation/Foundation.h>
#import <SafariServices/SafariServices.h>
#import <dlfcn.h>

// Per-user Mach service registered by the containing PassVault macOS app in the shared App Group.
@protocol PassVaultBrowserBroker <NSObject>
- (void)exchange:(NSData *)frame profile:(NSString *)profile reply:(void (^)(NSData * _Nullable))reply;
@end

static NSUInteger const kPassVaultMaxEnvelopeBytes = 65536;

@interface PassVaultSafariExtensionHandler : NSObject <NSExtensionRequestHandling>
@end

@implementation PassVaultSafariExtensionHandler

- (void)beginRequestWithExtensionContext:(NSExtensionContext *)context {
    NSExtensionItem *inputItem = context.inputItems.firstObject;
    NSDictionary *info = [inputItem isKindOfClass:[NSExtensionItem class]] ? inputItem.userInfo : nil;
    id message = info[SFExtensionMessageKey];
    NSString *group = [[NSBundle mainBundle] objectForInfoDictionaryKey:@"PassVaultAppGroup"];

    if (![message isKindOfClass:[NSDictionary class]] ||
        ![group isKindOfClass:[NSString class]] ||
        group.length == 0 ||
        [[NSFileManager defaultManager] containerURLForSecurityApplicationGroupIdentifier:group] == nil) {
        [context cancelRequestWithError:[NSError errorWithDomain:NSCocoaErrorDomain
                                                            code:NSPropertyListReadCorruptError
                                                        userInfo:nil]];
        return;
    }

    NSError *jsonError = nil;
    NSData *request = [NSJSONSerialization dataWithJSONObject:message options:0 error:&jsonError];
    if (request == nil || jsonError != nil || request.length > kPassVaultMaxEnvelopeBytes) {
        [context cancelRequestWithError:[NSError errorWithDomain:NSCocoaErrorDomain
                                                            code:NSPropertyListReadCorruptError
                                                        userInfo:nil]];
        return;
    }

    NSString *machService = [group stringByAppendingString:@".broker"];
    NSXPCConnection *connection = [[NSXPCConnection alloc] initWithMachServiceName:machService options:0];
    dispatch_queue_t queue = dispatch_queue_create("PassVault.Safari.exchange", DISPATCH_QUEUE_SERIAL);
    __block BOOL completed = NO;

    void (^finish)(NSData * _Nullable) = ^(NSData * _Nullable response) {
        dispatch_async(queue, ^{
            if (completed) {
                return;
            }
            completed = YES;
            [connection invalidate];

            if (response == nil || response.length > kPassVaultMaxEnvelopeBytes) {
                [context cancelRequestWithError:[NSError errorWithDomain:NSCocoaErrorDomain
                                                                    code:NSPropertyListReadCorruptError
                                                                userInfo:nil]];
                return;
            }

            NSError *parseError = nil;
            id frame = [NSJSONSerialization JSONObjectWithData:response
                                                       options:NSJSONReadingFragmentsAllowed
                                                         error:&parseError];
            if (frame == nil || parseError != nil) {
                [context cancelRequestWithError:[NSError errorWithDomain:NSCocoaErrorDomain
                                                                    code:NSPropertyListReadCorruptError
                                                                userInfo:nil]];
                return;
            }

            NSExtensionItem *replyItem = [[NSExtensionItem alloc] init];
            replyItem.userInfo = @{ SFExtensionMessageKey: frame };
            [context completeRequestReturningItems:@[ replyItem ] completionHandler:nil];
        });
    };

    connection.remoteObjectInterface = [NSXPCInterface interfaceWithProtocol:@protocol(PassVaultBrowserBroker)];
    connection.interruptionHandler = ^{ finish(nil); };
    connection.invalidationHandler = ^{ finish(nil); };
    [connection resume];

    NSString *profile = @"default";
    NSString * const *profileKeyPtr = (NSString * const *)dlsym(RTLD_DEFAULT, "SFExtensionProfileKey");
    if (profileKeyPtr != NULL && *profileKeyPtr != nil) {
        id profileObj = info[*profileKeyPtr];
        if ([profileObj isKindOfClass:[NSUUID class]]) {
            profile = [(NSUUID *)profileObj UUIDString];
        }
    }

    id<PassVaultBrowserBroker> broker = [connection remoteObjectProxyWithErrorHandler:^(NSError * _Nonnull error) {
        (void)error;
        finish(nil);
    }];
    if (broker == nil) {
        finish(nil);
        return;
    }

    [broker exchange:request profile:profile reply:finish];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(30 * NSEC_PER_SEC)), queue, ^{
        finish(nil);
    });
}

@end

extern int NSExtensionMain(int argc, const char * _Nullable argv[_Nonnull]);

int main(int argc, const char * _Nullable argv[_Nonnull]) {
    // Reference the principal class so dead_strip keeps the ObjC class metadata in the appex binary.
    (void)[PassVaultSafariExtensionHandler class];
    return NSExtensionMain(argc, argv);
}
