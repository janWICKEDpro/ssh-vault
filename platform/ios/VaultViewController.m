#if !__has_feature(objc_arc)
#error "VaultViewController.m requires -fobjc-arc"
#endif

#import "VaultViewController.h"
#import "BloodApp.h"
#import "ui_abi.h"
#import <QuartzCore/CAMetalLayer.h>
#import <math.h>
#import <string.h>

// HostEvent wire kinds: coordinates in 1/16 pt, timestamps in monotonic nanoseconds.
enum {
    VaultEvTick = 1,
    VaultEvResize = 2,
    VaultEvMove = 3,
    VaultEvDown = 4,
    VaultEvUp = 5,
    VaultEvScroll = 6,
    VaultEvKey = 7,
};
// ui.ios.EV_SELECT: UTF-16 selection bounds in `a` and `b`.
enum { VaultEvSelect = 256 };
// Request flags returned by blood_ios_event (bit 3 is reserved for host key-handled replies).
enum {
    VaultReqWantsFrame = 1,
    VaultReqWantsKeyboard = 2,
    VaultReqSnapshot = 4,
    VaultReqDragging = 16,
};

NS_ASSUME_NONNULL_BEGIN

@interface VaultSurface : UIView <UITextFieldDelegate>
@property(nonatomic) uint64_t handle;
@property(nonatomic) uint64_t field;
@property(nonatomic) uint64_t mirrored;
@property(nonatomic, copy, nullable) NSString *fieldText;
@property(nonatomic) NSRange fieldSelection;
@property(nonatomic, nullable) UiMetal *renderer;
@property(nonatomic, strong, nullable) NSURL *snapshotURL;
@property(nonatomic, weak, nullable) id<VaultActionDelegate> actionDelegate;
@property(nonatomic, copy, nullable) void (^onThemeMightHaveChanged)(void);
@property(nonatomic, strong, nullable) CADisplayLink *link;
@property(nonatomic, strong) UITextField *input;
@property(nonatomic) NSUInteger editorBytes;
@property(nonatomic, strong, nullable) NSDictionary<NSNumber *, UIAccessibilityElement *> *elements;
@property(nonatomic, weak, nullable) UITouch *finger;
@property(nonatomic) CGPoint origin;
@property(nonatomic) CGPoint previous;
@property(nonatomic) BOOL dragging;
@property(nonatomic) BOOL controlDrag;
@property(nonatomic) BOOL wantsKeyboard;
@property(nonatomic) BOOL mirroring;
@property(nonatomic) BOOL suspended;
@property(nonatomic) BOOL didNotifyOpen;
@property(nonatomic) BOOL hadPersistedSnapshot;
@property(nonatomic) BOOL retry;
@property(nonatomic) BOOL inFlight;
@property(nonatomic) CGSize size;
@property(nonatomic) CGFloat scale;
- (BOOL)send:(uint32_t)kind mods:(uint32_t)mods a:(int32_t)a b:(int32_t)b text:(nullable NSData *)text;
- (void)syncSystemThemeFromTraitCollection:(UITraitCollection *)traits redraw:(BOOL)redraw;
@end

@interface VaultElement : UIAccessibilityElement
@property(nonatomic) uint64_t node;
@end

NS_ASSUME_NONNULL_END

static UIAccessibilityTraits vaultA11yTraitsForNode(const UiA11yNode *node) {
    UIAccessibilityTraits traits = UIAccessibilityTraitStaticText;
    if (node->role == UI_A11Y_ROLE_BUTTON || node->role == UI_A11Y_ROLE_SWITCH) {
        traits = UIAccessibilityTraitButton;
        if (node->role == UI_A11Y_ROLE_SWITCH) {
            if (@available(iOS 17.0, *)) {
                traits |= UIAccessibilityTraitToggleButton;
            }
        }
    }
    if (node->flags & UI_A11Y_FLAG_DISABLED) {
        traits |= UIAccessibilityTraitNotEnabled;
    }
    if (node->flags & (UI_A11Y_FLAG_SELECTED | UI_A11Y_FLAG_CHECKED)) {
        traits |= UIAccessibilityTraitSelected;
    }
    return traits;
}

@implementation VaultElement
- (BOOL)accessibilityActivate {
    if (!(self.accessibilityTraits & UIAccessibilityTraitButton) ||
        (self.accessibilityTraits & UIAccessibilityTraitNotEnabled)) {
        return NO;
    }
    VaultSurface *surface = (VaultSurface *)self.accessibilityContainer;
    if (![surface isKindOfClass:VaultSurface.class] || surface.elements[@(_node)] != self) {
        return NO;
    }
    return [surface send:UI_EV_A11Y_ACTION
                    mods:UI_A11Y_ACT_PRESS
                       a:(int32_t)_node
                       b:(int32_t)(_node >> 32)
                    text:nil];
}
@end

// Active synchronous borrows keyed by Blood handle (main thread only).
// Never interpret a Blood handle integer as a native pointer.
static NSMapTable<NSNumber *, VaultSurface *> *activeSurfaces(void) {
    static NSMapTable<NSNumber *, VaultSurface *> *table;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        table = [NSMapTable strongToWeakObjectsMapTable];
    });
    return table;
}

static VaultSurface *borrowedSurface(uint64_t h) {
    if (!h || !NSThread.isMainThread) return nil;
    VaultSurface *s = [activeSurfaces() objectForKey:@(h)];
    return (s && s.inFlight && s.handle == h) ? s : nil;
}

static NSString *utf8Span(const uint8_t *p, uint64_t n, uint32_t start, uint32_t size) {
    if (!p || !size || start > n || size > n - start) return nil;
    return [[NSString alloc] initWithBytes:p + start length:size encoding:NSUTF8StringEncoding];
}

// Blood `ui.WindowHost` C ABI hooks fulfilled by `VaultSurface` + `VendorBloodUI/mac/metal_mac.m`.
float blood_ui_measure_text(
    uint64_t h,
    const uint8_t *p,
    uint64_t n,
    float pt,
    uint64_t weight,
    const uint8_t *family,
    uint64_t len
) {
    VaultSurface *s = borrowedSurface(h);
    if (!s || !s.renderer) return 0.0f;
    return ui_metal_measure_text(s.renderer, p, n, pt, (uint32_t)weight, family, len);
}

uint64_t blood_ui_font_metrics(uint64_t h, float size_pt, uint64_t face, float *out, uint64_t out_cap) {
    VaultSurface *s = borrowedSurface(h);
    if (!s || !s.renderer || !out || out_cap < 4u || face > UINT32_MAX) return 0;
    float metrics[4] = { 0 };
    if (!ui_metal_font_metrics(s.renderer, size_pt, (uint32_t)face, metrics)) return 0;
    memcpy(out, metrics, sizeof(metrics));
    return 4;
}

uint64_t blood_ui_toggle_fullscreen(uint64_t h) {
    (void)h;
    return 0;
}

uint64_t blood_ui_present_frame(
    uint64_t h,
    const QuadInst *q,
    uint64_t nq,
    const TriInst *tri,
    uint64_t nt,
    const IconRun *icons,
    uint64_t ni,
    const TextRun *runs,
    uint64_t nr,
    const uint8_t *bytes,
    uint64_t nb,
    const StrokeInst *lines,
    uint64_t nl,
    const ImageInst *images,
    uint64_t nm,
    const ClipRect *clips,
    uint64_t nc,
    uint64_t flags,
    uint64_t sidebar
) {
    VaultSurface *s = borrowedSurface(h);
    const uint64_t known_flags = 1uLL | 6uLL | (uint64_t)UI_PRESENT_OFFSCREEN | (uint64_t)UI_PRESENT_SYNC_TX;
    if (!s || !s.renderer || (flags & ~known_flags) != 0uLL || sidebar ||
        (nq | nt | ni | nr | nl | nc) > UINT32_MAX) {
        return 0;
    }
    bool offscreen = (flags & UI_PRESENT_OFFSCREEN) != 0uLL;
    bool sync_tx = ((flags & UI_PRESENT_SYNC_TX) != 0uLL) && NSThread.isMainThread;
    if (nm) NSLog(@"SSH Vault iOS: image uploads unavailable");

    // Extend the active theme's opaque root canvas seamlessly behind safe areas (Dynamic Island / Home bar).
    if (!offscreen && nq && q[0].fill[3] == 1.0f &&
        q[0].rect[2] >= s.size.width && q[0].rect[3] >= s.size.height) {
        CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceLinearSRGB);
        CGFloat rgba[4] = { q[0].fill[0], q[0].fill[1], q[0].fill[2], 1.0 };
        CGColorRef color = CGColorCreate(space, rgba);
        if (color) {
            s.superview.backgroundColor = [UIColor colorWithCGColor:color];
            CGColorRelease(color);
        }
        if (space) CGColorSpaceRelease(space);
    }

    uint64_t dropped = ui_metal_dropped_frames(s.renderer);
    uint64_t us = ui_metal_render_frame(
        s.renderer,
        q, (uint32_t)nq,
        tri, (uint32_t)nt,
        icons, (uint32_t)ni,
        runs, (uint32_t)nr,
        bytes, nb,
        lines, (uint32_t)nl,
        images, (uint32_t)nm,
        clips, (uint32_t)nc,
        0.0f,
        (sync_tx ? UI_METAL_FRAME_SYNC : 0u) | (offscreen ? UI_METAL_FRAME_OFFSCREEN : 0u)
    );
    if (sync_tx) ui_metal_trace_sync_tx(s.renderer, 8u, false, 0uLL);
    s.retry = ui_metal_dropped_frames(s.renderer) != dropped;
    return us;
}

uint64_t blood_ui_a11y_update(
    uint64_t h,
    const UiA11yNode *nodes,
    uint64_t count,
    const uint64_t *removed,
    uint64_t removedCount,
    const uint8_t *p,
    uint64_t n,
    uint64_t focus,
    uint64_t focusChanged
) {
    (void)removed;
    (void)focus;
    (void)focusChanged;
    VaultSurface *s = borrowedSurface(h);
    if (!s || count > UINT32_MAX || (count && !nodes) || (removedCount && !removed) || (n && !p)) {
        return 0;
    }

    // Focused single-line editor sync: a lone zero-area TextField pushed after visible().
    BOOL editor = count == 1 && nodes[0].role == UI_A11Y_ROLE_TEXT_FIELD &&
                  nodes[0].w == 0.0f && nodes[0].h == 0.0f;
    if (editor) {
        s.field = nodes[0].id;
        s.fieldText = nodes[0].value_len ? (utf8Span(p, n, nodes[0].value_at, nodes[0].value_len) ?: @"") : @"";
        uint32_t lo = nodes[0].pos_in_set;
        uint32_t hi = nodes[0].set_size >= lo ? nodes[0].set_size : lo;
        s.fieldSelection = NSMakeRange(lo, hi - lo);
        return 1;
    }

    s.field = 0;
    s.fieldText = nil;
    s.fieldSelection = NSMakeRange(0, 0);

    NSArray *prevOrdered = s.accessibilityElements;
    BOOL layoutChanged = (prevOrdered == nil && count > 0) || (prevOrdered.count != count);
    NSMutableArray *ordered = [NSMutableArray arrayWithCapacity:(NSUInteger)count];
    NSMutableDictionary *next = [NSMutableDictionary dictionaryWithCapacity:(NSUInteger)count];
    for (uint64_t i = 0; i < count; i++) {
        const UiA11yNode *node = &nodes[i];
        NSNumber *key = @(node->id);
        VaultElement *existing = (VaultElement *)s.elements[key];
        VaultElement *el = existing ?: [[VaultElement alloc] initWithAccessibilityContainer:s];
        CGRect frame = CGRectMake(node->x, node->y, node->w, node->h);
        if (!layoutChanged && (!existing || prevOrdered[(NSUInteger)i] != el ||
            !CGRectEqualToRect(el.accessibilityFrameInContainerSpace, frame))) {
            layoutChanged = YES;
        }
        el.node = node->id;
        el.accessibilityLabel = utf8Span(p, n, node->label_at, node->label_len);
        el.accessibilityValue = utf8Span(p, n, node->value_at, node->value_len);
        el.accessibilityTraits = vaultA11yTraitsForNode(node);
        el.accessibilityFrameInContainerSpace = frame;
        next[key] = el;
        [ordered addObject:el];
    }
    s.elements = next;
    s.accessibilityElements = ordered;
    if (layoutChanged) {
        UIAccessibilityPostNotification(UIAccessibilityLayoutChangedNotification, nil);
    }
    return 1;
}

uint64_t blood_ui_a11y_announce(uint64_t h, const uint8_t *p, uint64_t n, uint64_t polite) {
    VaultSurface *s = borrowedSurface(h);
    if (!s || !p || !n || n > UINT32_MAX) return 0;
    NSString *msg = utf8Span(p, n, 0, (uint32_t)n);
    if (!msg.length) return 0;
    NSAttributedString *attr = [[NSAttributedString alloc]
        initWithString:msg
            attributes:@{ UIAccessibilitySpeechAttributeQueueAnnouncement: @(polite != 0) }];
    UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, attr);
    return 1;
}

uint64_t blood_ui_set_ime_cursor(uint64_t h, const UiImeCursor *cursor, uint64_t count) {
    VaultSurface *s = borrowedSurface(h);
    if (!s || count != 1 || !cursor) return 0;
    if (cursor->active) {
        uint32_t lo = cursor->sel_start;
        uint32_t hi = cursor->sel_end >= lo ? cursor->sel_end : lo;
        s.fieldSelection = NSMakeRange(lo, hi - lo);
    }
    return 1;
}

static int32_t fixedPt(CGFloat x) {
    return (int32_t)lrint(x * 16.0);
}

@implementation VaultSurface

+ (Class)layerClass {
    return CAMetalLayer.class;
}

- (BOOL)canBecomeFirstResponder {
    return YES;
}

- (instancetype)initWithFrame:(CGRect)frame {
    if (!(self = [super initWithFrame:frame])) return nil;
    // Hidden system input session for software keyboard & IME; Blood renders every field.
    _input = [[UITextField alloc] initWithFrame:CGRectZero];
    _input.autocorrectionType = UITextAutocorrectionTypeNo;
    _input.spellCheckingType = UITextSpellCheckingTypeNo;
    _input.smartQuotesType = UITextSmartQuotesTypeNo;
    _input.smartDashesType = UITextSmartDashesTypeNo;
    _input.autocapitalizationType = UITextAutocapitalizationTypeNone;
    _input.returnKeyType = UIReturnKeyDone;
    _input.isAccessibilityElement = NO;
    _input.delegate = self;
    [self addSubview:_input];

    [self addGestureRecognizer:[[UIHoverGestureRecognizer alloc] initWithTarget:self action:@selector(hover:)]];

    NSNotificationCenter *nc = NSNotificationCenter.defaultCenter;
    [nc addObserver:self selector:@selector(edited:) name:UITextFieldTextDidChangeNotification object:_input];
    [nc addObserver:self selector:@selector(suspend:) name:UIApplicationWillResignActiveNotification object:nil];
    [nc addObserver:self selector:@selector(resume:) name:UIApplicationDidBecomeActiveNotification object:nil];
    return self;
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    [_link invalidate];
    _link = nil;
    if (!self.window) {
        [self suspend:nil];
        return;
    }
    _link = [CADisplayLink displayLinkWithTarget:self selector:@selector(tick:)];
    _link.paused = YES;
    [_link addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
    [self resume:nil];
}

- (void)dealloc {
    [NSNotificationCenter.defaultCenter removeObserver:self];
    [_link invalidate];
    if (_handle) blood_ios_close(_handle);
    if (_renderer) ui_metal_destroy(_renderer);
}

- (void)suspend:(nullable NSNotification *)notification {
    (void)notification;
    if (_handle) {
        [self.actionDelegate vaultShouldDrainActionsForHandle:_handle];
    }
    _finger = nil;
    _controlDrag = NO;
    _dragging = NO;
    _suspended = YES;
    _link.paused = YES;
}

- (void)resume:(nullable NSNotification *)notification {
    (void)notification;
    _suspended = NO;
    _size = CGSizeZero;
    [self setNeedsLayout];
}

- (void)syncSystemThemeFromTraitCollection:(UITraitCollection *)traits redraw:(BOOL)redraw {
    if (!_handle) return;
    UIUserInterfaceStyle style = traits.userInterfaceStyle;
    if (style == UIUserInterfaceStyleUnspecified) return;
    BOOL isDark = (style == UIUserInterfaceStyleDark);
    BOOL changed = blood_ios_set_system_theme(_handle, isDark);
    if (changed && redraw && !_suspended && _renderer && _size.width >= 1.0 && _size.height >= 1.0) {
        [self send:VaultEvTick mods:0 a:fixedPt(_size.width) b:fixedPt(_size.height) text:nil];
    }
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGSize size = CGSizeMake(floor(self.bounds.size.width), floor(self.bounds.size.height));
    CGFloat scale = self.window.screen.scale;
    if (_suspended || !self.window || size.width < 1.0 || size.height < 1.0 || scale <= 0.0) return;
    if (_handle && _renderer && CGSizeEqualToSize(_size, size) && _scale == scale) return;

    _finger = nil;
    _controlDrag = NO;
    _dragging = NO;

    if (!_handle) {
        NSData *data = _snapshotURL ? [NSData dataWithContentsOfURL:_snapshotURL] : nil;
        _hadPersistedSnapshot = (data.length > 0);
        _handle = blood_ios_open((const uint8_t *)data.bytes, (size_t)data.length);
        if (!_handle) {
            NSLog(@"SSH Vault iOS: cannot open Blood session: %s", blood_last_trap_msg());
            return;
        }
    }

    if (!_renderer) {
        _renderer = ui_metal_create(
            (__bridge void *)self.layer,
            (uint32_t)size.width,
            (uint32_t)size.height,
            (float)scale,
            false
        );
        if (!_renderer) {
            NSLog(@"SSH Vault iOS: cannot initialize Metal renderer");
            return;
        }
    } else {
        ui_metal_resize(_renderer, (uint32_t)size.width, (uint32_t)size.height, (float)scale);
    }

    _size = size;
    _scale = scale;

    if (!_didNotifyOpen) {
        _didNotifyOpen = YES;
        if (!_hadPersistedSnapshot) {
            [self syncSystemThemeFromTraitCollection:self.traitCollection redraw:NO];
        }
        [self.actionDelegate vaultDidOpenHandle:_handle];
        if (self.onThemeMightHaveChanged) {
            self.onThemeMightHaveChanged();
        }
    }

    [self send:VaultEvResize mods:0 a:fixedPt(size.width) b:fixedPt(size.height) text:nil];
}

- (void)tick:(CADisplayLink *)link {
    (void)link;
    [self send:_retry ? VaultEvResize : VaultEvTick
          mods:0
             a:fixedPt(_size.width)
             b:fixedPt(_size.height)
          text:nil];
}

- (NSRange)selection {
    NSString *current = _input.text ?: @"";
    UITextRange *r = _input.selectedTextRange;
    if (!r) return NSMakeRange(current.length, 0);
    NSInteger start = [_input offsetFromPosition:_input.beginningOfDocument toPosition:r.start];
    NSInteger len = [_input offsetFromPosition:r.start toPosition:r.end];
    if (start < 0) start = 0;
    if (len < 0) len = 0;
    NSUInteger uStart = MIN((NSUInteger)start, current.length);
    NSUInteger uLen = MIN((NSUInteger)len, current.length - uStart);
    return NSMakeRange(uStart, uLen);
}

// Mirrors Blood's focused field text and selection into the hidden UITextField.
- (void)mirror:(BOOL)edited {
    if (!_fieldText) return;
    BOOL switched = _mirrored != _field;
    if (!switched && _input.markedTextRange) return;
    NSString *current = _input.text ?: @"";
    NSRange at = _fieldSelection;
    if (edited && !switched) {
        at = [self selection];
        if (![current isEqualToString:_fieldText]) {
            NSUInteger tail = current.length >= NSMaxRange(at) ? current.length - NSMaxRange(at) : 0;
            at = NSMakeRange(_fieldText.length > tail ? _fieldText.length - tail : 0, 0);
        }
    }
    BOOL replaced = switched || ![current isEqualToString:_fieldText];
    if (replaced) _input.text = _fieldText;
    _mirrored = _field;
    NSUInteger n = _fieldText.length;
    NSUInteger start = MIN(at.location, n);
    NSUInteger end = MIN(NSMaxRange(at), n);
    NSRange clamped = NSMakeRange(start, end >= start ? end - start : 0);
    if (!replaced && NSEqualRanges(clamped, [self selection])) return;
    UITextPosition *a = [_input positionFromPosition:_input.beginningOfDocument offset:(NSInteger)clamped.location];
    UITextPosition *b = [_input positionFromPosition:_input.beginningOfDocument offset:(NSInteger)NSMaxRange(clamped)];
    if (a && b) _input.selectedTextRange = [_input textRangeFromPosition:a toPosition:b];
}

// Defers keyboard focus changes while a touch is active so keyboardLayoutGuide resizes
// never cancel an in-flight button press or drag.
- (void)syncKeyboard:(BOOL)edited {
    if (_wantsKeyboard) {
        _mirroring = YES;
        if (_input.isFirstResponder) {
            [self mirror:edited];
        } else if (!_finger) {
            [self mirror:NO];
            if ([_input becomeFirstResponder]) [self mirror:NO];
        }
        _mirroring = NO;
    } else if (!_finger && (_input.isFirstResponder || _input.hasText || _mirrored)) {
        _mirroring = YES;
        if (_input.isFirstResponder) [_input resignFirstResponder];
        _input.text = @"";
        _mirrored = 0;
        _mirroring = NO;
    }
}

- (BOOL)send:(uint32_t)kind mods:(uint32_t)mods a:(int32_t)a b:(int32_t)b text:(nullable NSData *)text {
    if (_suspended || !_renderer || !_handle || _inFlight || !NSThread.isMainThread) return NO;

    uint64_t handle = _handle;
    NSNumber *key = @(handle);
    NSMapTable<NSNumber *, VaultSurface *> *active = activeSurfaces();
    if ([active objectForKey:key]) return NO;

    _inFlight = YES;
    [active setObject:self forKey:key];
    uint32_t requests = blood_ios_event(
        handle,
        kind,
        mods,
        a,
        b,
        (uint64_t)(CACurrentMediaTime() * 1e9),
        UIAccessibilityIsReduceMotionEnabled(),
        (const uint8_t *)text.bytes,
        (size_t)text.length
    );
    if ([active objectForKey:key] == self) [active removeObjectForKey:key];
    _inFlight = NO;

    if (blood_last_trap_code()) {
        NSLog(@"SSH Vault iOS: Blood event failed: %s", blood_last_trap_msg());
        _link.paused = YES;
        return NO;
    }

    _link.paused = !_retry && !(requests & VaultReqWantsFrame);
    if (kind == VaultEvDown && _finger) {
        _controlDrag = (requests & VaultReqDragging) != 0;
    } else if (!_finger) {
        _controlDrag = NO;
    }

    // Drain outbound platform actions FIRST (SaveVaultEnvelope / DeleteVaultEnvelope / Share / Copy)
    // before writing UI preferences snapshot so resets cannot race disk cleanup.
    [self.actionDelegate vaultShouldDrainActionsForHandle:handle];

    if ((requests & VaultReqSnapshot) && _snapshotURL) {
        NSMutableData *data = [NSMutableData dataWithLength:8192];
        uint64_t n = blood_ios_snapshot(handle, (uint8_t *)data.mutableBytes, (size_t)data.length);
        if (n > data.length) {
            data.length = (NSUInteger)n;
            n = blood_ios_snapshot(handle, (uint8_t *)data.mutableBytes, (size_t)data.length);
        }
        NSError *error = nil;
        if (n && n <= data.length) data.length = (NSUInteger)n;
        NSDataWritingOptions writeOpts = NSDataWritingAtomic | NSDataWritingFileProtectionComplete;
        if (!n || n > data.length || ![data writeToURL:_snapshotURL options:writeOpts error:&error]) {
            NSLog(@"SSH Vault iOS: cannot save snapshot: %@", error);
        }
    }

    _editorBytes = requests >> 8;
    _wantsKeyboard = (requests & VaultReqWantsKeyboard) != 0;
    [self syncKeyboard:kind == UI_EV_COMMIT || kind == UI_EV_PREEDIT];

    if (self.onThemeMightHaveChanged) {
        self.onThemeMightHaveChanged();
    }

    return YES;
}

- (void)point:(uint32_t)kind at:(CGPoint)p {
    [self send:kind mods:0 a:fixedPt(p.x) b:fixedPt(p.y) text:nil];
}

- (void)hover:(UIHoverGestureRecognizer *)recognizer {
    if (!_finger) {
        CGPoint p = recognizer.state == UIGestureRecognizerStateEnded
            ? CGPointMake(-1.0, -1.0)
            : [recognizer locationInView:self];
        [self point:VaultEvMove at:p];
    }
}

- (void)touchesBegan:(NSSet<UITouch *> *)touches withEvent:(nullable UIEvent *)event {
    (void)event;
    _finger = touches.anyObject;
    _origin = _previous = [_finger locationInView:self];
    _dragging = NO;
    _controlDrag = NO;
    [self point:VaultEvDown at:_origin];
}

- (void)track:(UITouch *)touch {
    CGPoint p = [touch locationInView:self];
    if (_controlDrag) {
        if (!CGPointEqualToPoint(p, _previous)) {
            _previous = p;
            [self point:VaultEvMove at:p];
        }
        return;
    }
    if (!_dragging && hypot(p.x - _origin.x, p.y - _origin.y) > 7.0) {
        _dragging = YES;
        [self point:UI_EV_BLUR at:_origin];
    }
    if (_dragging) {
        [self send:VaultEvScroll mods:0 a:0 b:fixedPt(p.y - _previous.y) text:nil];
        _previous = p;
    }
}

- (void)touchesMoved:(NSSet<UITouch *> *)touches withEvent:(nullable UIEvent *)event {
    (void)event;
    if (_finger && [touches containsObject:_finger]) [self track:_finger];
}

- (void)touchesEnded:(NSSet<UITouch *> *)touches withEvent:(nullable UIEvent *)event {
    (void)event;
    if (!_finger || ![touches containsObject:_finger]) return;
    UITouch *touch = _finger;
    [self track:touch];
    BOOL wasDragging = _dragging;
    _finger = nil;
    _controlDrag = NO;
    _dragging = NO;
    if (!wasDragging) {
        [self point:VaultEvUp at:[touch locationInView:self]];
    } else {
        [self syncKeyboard:NO];
    }
}

- (void)touchesCancelled:(NSSet<UITouch *> *)touches withEvent:(nullable UIEvent *)event {
    (void)event;
    if (!_finger || (touches && ![touches containsObject:_finger])) return;
    _finger = nil;
    _controlDrag = NO;
    _dragging = NO;
    [self point:UI_EV_BLUR at:_origin];
}

- (BOOL)accessibilityScroll:(UIAccessibilityScrollDirection)direction {
    if (direction != UIAccessibilityScrollDirectionDown && direction != UIAccessibilityScrollDirectionUp) {
        return NO;
    }
    [self point:VaultEvMove at:CGPointMake(_size.width * 0.5, _size.height * 0.5)];
    CGFloat delta = (_size.height / 3.0) * (direction == UIAccessibilityScrollDirectionDown ? -1.0 : 1.0);
    [self send:VaultEvScroll mods:0 a:0 b:fixedPt(delta) text:nil];
    UIAccessibilityPostNotification(UIAccessibilityPageScrolledNotification, nil);
    return YES;
}

- (void)textFieldDidChangeSelection:(UITextField *)field {
    if (_mirroring || _inFlight || !_wantsKeyboard || _mirrored != _field ||
        !_fieldText || field.markedTextRange) {
        return;
    }
    NSString *current = field.text ?: @"";
    if (![current isEqualToString:_fieldText]) return;
    NSRange r = [self selection];
    if (!NSEqualRanges(r, _fieldSelection)) {
        _fieldSelection = r;
        [self send:VaultEvSelect mods:0 a:(int32_t)r.location b:(int32_t)NSMaxRange(r) text:nil];
    }
}

- (void)edited:(NSNotification *)notification {
    (void)notification;
    if (_mirroring || !_wantsKeyboard) return;
    NSData *text = [(_input.text ?: @"") dataUsingEncoding:NSUTF8StringEncoding];
    [self send:_input.markedTextRange ? UI_EV_PREEDIT : UI_EV_COMMIT mods:0 a:0 b:0 text:text];
    [self textFieldDidChangeSelection:_input];
}

- (BOOL)textField:(UITextField *)field
    shouldChangeCharactersInRange:(NSRange)range
                replacementString:(NSString *)replacement {
    NSString *current = field.text ?: @"";
    if (NSMaxRange(range) > current.length) return NO;
    NSString *value = [current stringByReplacingCharactersInRange:range withString:replacement];
    NSUInteger oldBytes = [current lengthOfBytesUsingEncoding:NSUTF8StringEncoding];
    NSUInteger newBytes = [value lengthOfBytesUsingEncoding:NSUTF8StringEncoding];
    return (newBytes <= _editorBytes || newBytes < oldBytes) &&
           [value rangeOfCharacterFromSet:NSCharacterSet.newlineCharacterSet].location == NSNotFound;
}

- (BOOL)textFieldShouldReturn:(UITextField *)field {
    if (!field.markedTextRange) {
        [self send:VaultEvKey mods:0 a:UI_KEY_ENTER b:0 text:nil];
    }
    return NO;
}

- (void)pressesBegan:(NSSet<UIPress *> *)presses withEvent:(nullable UIPressesEvent *)event {
    if (_input.isFirstResponder && _input.markedTextRange) {
        [super pressesBegan:presses withEvent:event];
        return;
    }
    UIKey *key = presses.anyObject.key;
    if (key && (key.keyCode == UIKeyboardHIDUsageKeyboardEscape ||
                key.keyCode == UIKeyboardHIDUsageKeyboardTab ||
                key.keyCode == UIKeyboardHIDUsageKeyboardReturnOrEnter)) {
        int32_t code = key.keyCode == UIKeyboardHIDUsageKeyboardEscape ? UI_KEY_ESCAPE :
                       key.keyCode == UIKeyboardHIDUsageKeyboardTab ? UI_KEY_TAB : UI_KEY_ENTER;
        uint32_t mods = (key.modifierFlags & UIKeyModifierShift) ? UI_MOD_SHIFT : 0u;
        [self send:VaultEvKey mods:mods a:code b:0 text:nil];
    } else {
        [super pressesBegan:presses withEvent:event];
    }
}

@end

@implementation VaultViewController {
    NSURL *_snapshotURL;
    VaultSurface *_surface;
    BOOL _statusBarKnown;
    BOOL _lastStatusBarDark;
}

- (instancetype)initWithSnapshotURL:(NSURL *)url
                     actionDelegate:(nullable id<VaultActionDelegate>)delegate {
    if ((self = [super initWithNibName:nil bundle:nil])) {
        _snapshotURL = url;
        _actionDelegate = delegate;
    }
    return self;
}

- (instancetype)initWithSnapshotURL:(NSURL *)url {
    return [self initWithSnapshotURL:url actionDelegate:nil];
}

- (void)setActionDelegate:(nullable id<VaultActionDelegate>)actionDelegate {
    _actionDelegate = actionDelegate;
    _surface.actionDelegate = actionDelegate;
}

- (UIStatusBarStyle)preferredStatusBarStyle {
    uint64_t handle = _surface.handle;
    BOOL dark = handle ? blood_ios_is_dark(handle) : YES;
    return dark ? UIStatusBarStyleLightContent : UIStatusBarStyleDarkContent;
}

- (void)syncStatusBarAppearance {
    uint64_t handle = _surface.handle;
    BOOL dark = handle ? blood_ios_is_dark(handle) : YES;
    if (_statusBarKnown && _lastStatusBarDark == dark) return;
    _statusBarKnown = YES;
    _lastStatusBarDark = dark;
    [self setNeedsStatusBarAppearanceUpdate];
}

- (void)viewDidLoad {
    [super viewDidLoad];

    _surface = [[VaultSurface alloc] initWithFrame:CGRectZero];
    _surface.snapshotURL = _snapshotURL;
    _surface.actionDelegate = _actionDelegate;
    _surface.translatesAutoresizingMaskIntoConstraints = NO;

    __weak typeof(self) weakSelf = self;
    _surface.onThemeMightHaveChanged = ^{
        [weakSelf syncStatusBarAppearance];
    };

    [self.view addSubview:_surface];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [_surface.topAnchor constraintEqualToAnchor:safe.topAnchor],
        [_surface.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [_surface.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [_surface.bottomAnchor constraintEqualToAnchor:self.view.keyboardLayoutGuide.topAnchor],
    ]];

    if (@available(iOS 17.0, *)) {
        [self registerForTraitChanges:@[UITraitUserInterfaceStyle.class]
                          withHandler:^(__kindof id<UITraitEnvironment> traitEnvironment,
                                        UITraitCollection *previousCollection) {
            (void)previousCollection;
            VaultViewController *strongSelf = weakSelf;
            if (!strongSelf) return;
            [strongSelf->_surface syncSystemThemeFromTraitCollection:traitEnvironment.traitCollection
                                                              redraw:YES];
            [strongSelf syncStatusBarAppearance];
        }];
    }
}

@end
