#import <UIKit/UIKit.h>
#import <stdint.h>

NS_ASSUME_NONNULL_BEGIN

/// Receives main-thread vault lifecycle and outbound action notifications from
/// `VaultViewController` (implemented in Swift by `VaultPlatformBridge`).
#ifdef NS_SWIFT_UI_ACTOR
NS_SWIFT_UI_ACTOR
#endif
@protocol VaultActionDelegate <NSObject>
- (void)vaultDidOpenHandle:(uint64_t)handle NS_SWIFT_NAME(vaultDidOpenHandle(_:));
- (void)vaultShouldDrainActionsForHandle:(uint64_t)handle NS_SWIFT_NAME(vaultShouldDrainActions(forHandle:));
@end

/// Full-screen UIKit + Metal controller driving Blood's `ui.ios.Surface` for `ssh-vault`.
/// Main thread only.
@interface VaultViewController : UIViewController

@property(nonatomic, weak, nullable) id<VaultActionDelegate> actionDelegate;

- (instancetype)initWithSnapshotURL:(NSURL *)url
                     actionDelegate:(nullable id<VaultActionDelegate>)delegate NS_DESIGNATED_INITIALIZER;
- (instancetype)initWithSnapshotURL:(NSURL *)url;
- (instancetype)initWithNibName:(nullable NSString *)nibNameOrNil
                         bundle:(nullable NSBundle *)nibBundleOrNil NS_UNAVAILABLE;
- (nullable instancetype)initWithCoder:(NSCoder *)coder NS_UNAVAILABLE;

@end

NS_ASSUME_NONNULL_END
