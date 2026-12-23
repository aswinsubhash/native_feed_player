import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:native_feed_player/native_feed_player.dart';

import 'support/recording_platform.dart';

void main() {
  late RecordingFeedPlayerPlatform platform;
  late FeedPlayer player;

  setUp(() async {
    platform = RecordingFeedPlayerPlatform();
    player = FeedPlayer(platform: platform);
    await player.initialize();
    await player.setSources(<FeedSource>[
      const FeedSource(id: 'a', uri: 'https://example.test/a.mp4'),
      const FeedSource(id: 'b', uri: 'https://example.test/b.mp4'),
    ]);
  });

  tearDown(() async {
    await platform.close();
  });

  Future<Widget> wrap(FeedController controller, {BoxFit? fit}) async {
    return MaterialApp(
      home: NativeVideoView(
        controller: controller,
        renderMode: RenderMode.texture,
        fit: fit,
        placeholder: const Text('poster'),
      ),
    );
  }

  test(
    'first frame observation starts when the controller is created',
    () async {
      final FeedController controller = await player.controllerFor('a');

      platform.emitMetrics(
        controllerId: controller.controllerId,
        firstFrameLatencyMs: 75,
      );

      expect(
        await controller.firstFrameRendered,
        const Duration(milliseconds: 75),
      );
    },
  );

  test(
    'first frame observation fails when the controller is released',
    () async {
      final FeedController controller = await player.controllerFor('a');
      final Future<void> expectation = expectLater(
        controller.firstFrameRendered,
        throwsA(isA<ControllerReleasedError>()),
      );

      platform.emitRelease(
        controllerId: controller.controllerId,
        reason: ControllerReleaseReason.evicted,
      );

      await expectation;
    },
  );

  test('first frame future identity is stable within an error zone', () async {
    final FeedController controller = await player.controllerFor('a');
    final Future<Duration> first = controller.firstFrameRendered;
    expect(controller.firstFrameRendered, same(first));
    runZoned(() {
      expect(controller.firstFrameRendered, same(first));
    });
    final Future<void> failure = expectLater(
      first,
      throwsA(isA<ControllerReleasedError>()),
    );
    controller.markReleased(ControllerReleaseReason.disposed);
    await failure;
    expect(controller.firstFrameRendered, same(first));
  });

  for (final bool releasedBeforeListen in <bool>[false, true]) {
    test(
      'first frame release reaches its listener error zone (late=$releasedBeforeListen)',
      () async {
        late FeedController controller;
        final List<Object> creatorErrors = <Object>[];
        final List<Object> listenerErrors = <Object>[];
        final Completer<Object> observed = Completer<Object>();
        runZonedGuarded(() {
          controller = FeedController(
            controllerId: 99,
            sourceId: 'cross-zone',
            platform: platform,
          );
        }, (Object error, StackTrace _) => creatorErrors.add(error));
        if (releasedBeforeListen) {
          controller.markReleased(ControllerReleaseReason.evicted);
          await Future<void>.delayed(Duration.zero);
        }
        runZonedGuarded(() {
          controller.firstFrameRendered.then<void>(
            (_) => observed.complete(StateError('Unexpected frame')),
            onError: (Object error, StackTrace _) => observed.complete(error),
          );
        }, (Object error, StackTrace _) => listenerErrors.add(error));
        if (!releasedBeforeListen) {
          controller.markReleased(ControllerReleaseReason.evicted);
        }
        await Future<void>.delayed(Duration.zero);
        expect(creatorErrors, isEmpty);
        expect(listenerErrors, isEmpty);
        expect(observed.isCompleted, isTrue);
        expect(await observed.future, isA<ControllerReleasedError>());
      },
    );
  }

  testWidgets('attaches a texture and renders it', (WidgetTester tester) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    expect(platform.attachedTextureControllerIds, <int>[
      controller.controllerId,
    ]);
    expect(find.byType(Texture), findsOneWidget);
  });

  testWidgets('shows the placeholder until the first frame', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    expect(find.text('poster'), findsOneWidget);

    platform.emitMetrics(
      controllerId: controller.controllerId,
      firstFrameLatencyMs: 120,
    );
    await tester.pump();
    await tester.pump();

    expect(
      find.text('poster'),
      findsNothing,
      reason: 'the poster must disappear once a frame is actually rendered',
    );
  });

  testWidgets('sizes the surface from the reported video size', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    platform.emitVideoSize(
      controllerId: controller.controllerId,
      width: 1080,
      height: 1920,
    );
    await tester.pump();
    await tester.pump();

    expect(
      find.byType(FittedBox),
      findsOneWidget,
      reason: 'a known size switches the surface to fit-based sizing',
    );
    expect(tester.widget<FittedBox>(find.byType(FittedBox)).fit, BoxFit.cover);
    final Iterable<SizedBox> sized = tester.widgetList<SizedBox>(
      find.byType(SizedBox),
    );
    expect(
      sized.any((SizedBox box) => box.width == 1080 && box.height == 1920),
      isTrue,
      reason: 'the surface is sized to the reported video dimensions',
    );
  });

  testWidgets('adaptive fit contains landscape videos', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    platform.emitVideoSize(
      controllerId: controller.controllerId,
      width: 1920,
      height: 1080,
    );
    await tester.pump();
    await tester.pump();

    expect(
      tester.widget<FittedBox>(find.byType(FittedBox)).fit,
      BoxFit.contain,
    );
  });

  testWidgets('adaptive fit accounts for rotated portrait videos', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    platform.emitVideoSize(
      controllerId: controller.controllerId,
      width: 1920,
      height: 1080,
      rotationDegrees: 90,
    );
    await tester.pump();
    await tester.pump();

    expect(tester.widget<FittedBox>(find.byType(FittedBox)).fit, BoxFit.cover);
    final Iterable<SizedBox> sized = tester.widgetList<SizedBox>(
      find.byType(SizedBox),
    );
    expect(
      sized.any((SizedBox box) => box.width == 1080 && box.height == 1920),
      isTrue,
    );
  });

  testWidgets('explicit fit overrides adaptive landscape sizing', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller, fit: BoxFit.cover));
    await tester.pump();

    platform.emitVideoSize(
      controllerId: controller.controllerId,
      width: 1920,
      height: 1080,
    );
    await tester.pump();
    await tester.pump();

    expect(tester.widget<FittedBox>(find.byType(FittedBox)).fit, BoxFit.cover);
  });

  testWidgets('swapping controllers detaches the old texture', (
    WidgetTester tester,
  ) async {
    final FeedController first = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(first));
    await tester.pump();

    final FeedController second = await player.controllerFor('b');
    await tester.pumpWidget(await wrap(second));
    await tester.pump();
    await tester.pump();

    expect(platform.detachedTextureControllerIds, contains(first.controllerId));
    expect(platform.attachedTextureControllerIds, <int>[
      first.controllerId,
      second.controllerId,
    ]);
  });

  testWidgets(
    'stale texture completion is detached before attaching the next',
    (WidgetTester tester) async {
      final FeedController first = await player.controllerFor('a');
      final FeedController second = await player.controllerFor('b');
      final Completer<int> attachment = Completer<int>();
      platform.nextAttachTexture = attachment;

      await tester.pumpWidget(await wrap(first));
      await tester.pump();
      await tester.pumpWidget(await wrap(second));
      attachment.complete(1001);
      await tester.pump();
      await tester.pump();

      expect(platform.attachmentOperations, <String>[
        'attachTexture:${first.controllerId}',
        'detachTexture:${first.controllerId}',
        'attachTexture:${second.controllerId}',
      ]);
      expect(tester.widget<Texture>(find.byType(Texture)).textureId, 1002);
    },
  );

  testWidgets('detach completes before a replacement texture attaches', (
    WidgetTester tester,
  ) async {
    final FeedController first = await player.controllerFor('a');
    final FeedController second = await player.controllerFor('b');
    await tester.pumpWidget(await wrap(first));
    await tester.pump();
    final Completer<void> detachment = Completer<void>();
    platform.nextDetachTexture = detachment;

    await tester.pumpWidget(await wrap(second));
    await tester.pump();

    expect(platform.attachedTextureControllerIds, <int>[first.controllerId]);
    detachment.complete();
    await tester.pump();
    await tester.pump();

    expect(platform.attachedTextureControllerIds, <int>[
      first.controllerId,
      second.controllerId,
    ]);
  });

  testWidgets('a stale widget cannot detach a replacement output', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    Widget output(String key) => NativeVideoView(
      key: ValueKey<String>(key),
      controller: controller,
      renderMode: RenderMode.texture,
    );
    Widget scene({required bool old, required bool replacement}) => MaterialApp(
      home: Stack(
        children: <Widget>[
          if (old)
            Positioned.fill(
              key: const ValueKey<String>('old'),
              child: output('old'),
            ),
          if (replacement)
            Positioned.fill(
              key: const ValueKey<String>('replacement'),
              child: output('replacement'),
            ),
        ],
      ),
    );

    await tester.pumpWidget(scene(old: true, replacement: false));
    await tester.pump();
    await tester.pumpWidget(scene(old: true, replacement: true));
    await tester.pump();
    final int detachments = platform.detachedTextureControllerIds.length;
    await tester.pumpWidget(scene(old: false, replacement: true));
    await tester.pump();

    expect(platform.detachedTextureControllerIds, hasLength(detachments));
    expect(find.byType(Texture), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump();
    expect(platform.detachedTextureControllerIds, hasLength(detachments + 1));
  });

  testWidgets('disposing a replacement restores the previous output', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    Widget scene({required bool replacement}) => MaterialApp(
      home: Stack(
        children: <Widget>[
          NativeVideoView(
            controller: controller,
            renderMode: RenderMode.texture,
          ),
          if (replacement)
            NativeVideoView(
              controller: controller,
              renderMode: RenderMode.texture,
            ),
        ],
      ),
    );

    await tester.pumpWidget(scene(replacement: false));
    await tester.pumpWidget(scene(replacement: true));
    await tester.pump();
    expect(platform.attachedTextureControllerIds, hasLength(2));

    await tester.pumpWidget(scene(replacement: false));
    await tester.pumpAndSettle();
    expect(platform.attachmentOperations, <String>[
      'attachTexture:${controller.controllerId}',
      'attachTexture:${controller.controllerId}',
      'detachTexture:${controller.controllerId}',
      'attachTexture:${controller.controllerId}',
    ]);
    expect(find.byType(Texture), findsOneWidget);
  });

  testWidgets('a failed detach does not block the next controller', (
    WidgetTester tester,
  ) async {
    final FeedController a = await player.controllerFor('a');
    final FeedController b = await player.controllerFor('b');
    await tester.pumpWidget(await wrap(a));
    await tester.pump();
    final Completer<void> detachment = Completer<void>();
    platform.nextDetachTexture = detachment;
    await tester.pumpWidget(await wrap(b));
    await tester.pump();
    detachment.completeError(StateError('detach failed'));
    await tester.pumpAndSettle();

    expect(tester.takeException(), isA<StateError>());
    expect(platform.attachedTextureControllerIds.last, b.controllerId);
    expect(find.byType(Texture), findsOneWidget);
  });

  testWidgets(
    'replacement widgets serialize in-flight controller attachments',
    (WidgetTester tester) async {
      final FeedController controller = await player.controllerFor('a');
      final Completer<int> attachment = Completer<int>();
      platform.nextAttachTexture = attachment;
      Widget scene(String key) => MaterialApp(
        home: NativeVideoView(
          key: ValueKey<String>(key),
          controller: controller,
          renderMode: RenderMode.texture,
        ),
      );

      await tester.pumpWidget(scene('old'));
      await tester.pump();
      await tester.pumpWidget(scene('replacement'));
      await tester.pump();
      expect(platform.attachedTextureControllerIds, hasLength(1));

      attachment.complete(1001);
      await tester.pump();
      await tester.pump();

      expect(platform.attachmentOperations, <String>[
        'attachTexture:${controller.controllerId}',
        'detachTexture:${controller.controllerId}',
        'attachTexture:${controller.controllerId}',
      ]);
      expect(find.byType(Texture), findsOneWidget);
    },
  );

  testWidgets('changing render mode rebinds the same controller', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    await tester.pumpWidget(
      MaterialApp(
        home: NativeVideoView(
          controller: controller,
          renderMode: RenderMode.platformView,
        ),
      ),
    );
    await tester.pump();
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();
    await tester.pump();

    expect(platform.detachedTextureControllerIds, <int>[
      controller.controllerId,
    ]);
    expect(platform.attachedTextureControllerIds, <int>[
      controller.controllerId,
      controller.controllerId,
    ]);
  });

  testWidgets('attachment failures are reported to Flutter', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    platform.attachTextureError = StateError('attach failed');

    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    expect(tester.takeException(), isA<StateError>());
    expect(find.byType(Texture), findsNothing);
  });

  testWidgets('released controllers clear their texture output', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    platform.emitRelease(
      controllerId: controller.controllerId,
      reason: ControllerReleaseReason.evicted,
    );
    await controller.onReleased;
    await tester.pump();
    await tester.pump();

    expect(find.byType(Texture), findsNothing);
    expect(platform.detachedTextureControllerIds, <int>[
      controller.controllerId,
    ]);
  });

  testWidgets('disposal detaches the texture', (WidgetTester tester) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    await tester.pumpWidget(const MaterialApp(home: SizedBox.shrink()));
    await tester.pump();

    expect(platform.detachedTextureControllerIds, <int>[
      controller.controllerId,
    ]);
  });

  testWidgets('a released controller is never attached', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    platform.emitRelease(
      controllerId: controller.controllerId,
      reason: ControllerReleaseReason.evicted,
    );
    await controller.onReleased;

    await tester.pumpWidget(await wrap(controller));
    await tester.pump();

    expect(platform.attachedTextureControllerIds, isEmpty);
  });

  testWidgets('adaptive fit keeps the existing iOS platform view', (
    WidgetTester tester,
  ) async {
    debugDefaultTargetPlatformOverride = TargetPlatform.iOS;
    try {
      final FeedController controller = await player.controllerFor('a');
      await tester.pumpWidget(
        MaterialApp(
          home: NativeVideoView(
            controller: controller,
            renderMode: RenderMode.platformView,
          ),
        ),
      );
      await tester.pump();
      final Element original = tester.element(find.byType(UiKitView));

      platform.emitVideoSize(
        controllerId: controller.controllerId,
        width: 1920,
        height: 1080,
      );
      await tester.pump();
      await tester.pump();

      final UiKitView view = tester.widget<UiKitView>(find.byType(UiKitView));
      expect(view.creationParams, <String, Object>{'fit': 'contain'});
      expect(tester.element(find.byType(UiKitView)), same(original));
    } finally {
      debugDefaultTargetPlatformOverride = null;
    }
  });

  testWidgets('explicit fit changes replace the iOS platform view', (
    WidgetTester tester,
  ) async {
    debugDefaultTargetPlatformOverride = TargetPlatform.iOS;
    try {
      final FeedController controller = await player.controllerFor('a');
      Widget build(BoxFit fit) => MaterialApp(
        home: NativeVideoView(
          controller: controller,
          renderMode: RenderMode.platformView,
          fit: fit,
        ),
      );

      await tester.pumpWidget(build(BoxFit.cover));
      await tester.pump();
      final Element original = tester.element(find.byType(UiKitView));

      await tester.pumpWidget(build(BoxFit.contain));
      await tester.pump();

      expect(tester.element(find.byType(UiKitView)), isNot(same(original)));
    } finally {
      debugDefaultTargetPlatformOverride = null;
    }
  });

  testWidgets('fit and size changes keep the Android platform view attached', (
    WidgetTester tester,
  ) async {
    debugDefaultTargetPlatformOverride = TargetPlatform.android;
    try {
      final FeedController controller = await player.controllerFor('a');
      Widget build(BoxFit fit) => MaterialApp(
        home: NativeVideoView(
          controller: controller,
          renderMode: RenderMode.platformView,
          fit: fit,
        ),
      );

      await tester.pumpWidget(build(BoxFit.cover));
      await tester.pump();
      final Element original = tester.element(find.byType(AndroidView));

      await tester.pumpWidget(build(BoxFit.contain));
      await tester.pump();
      platform.emitVideoSize(
        controllerId: controller.controllerId,
        width: 1080,
        height: 1920,
      );
      await tester.pump();
      await tester.pump();

      expect(find.byType(FittedBox), findsOneWidget);
      expect(tester.element(find.byType(AndroidView)), same(original));
      expect(platform.detachedViewControllerIds, isEmpty);
    } finally {
      debugDefaultTargetPlatformOverride = null;
    }
  });

  testWidgets('Android creation attaches the latest controller after a swap', (
    WidgetTester tester,
  ) async {
    debugDefaultTargetPlatformOverride = TargetPlatform.android;
    final Completer<int> creation = Completer<int>();
    int created = 0;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform_views,
      (MethodCall call) async {
        if (call.method == 'create') {
          created++;
          return creation.future;
        }
        return null;
      },
    );
    try {
      final FeedController a = await player.controllerFor('a');
      final FeedController b = await player.controllerFor('b');
      Widget view(FeedController controller) => MaterialApp(
        home: NativeVideoView(
          controller: controller,
          renderMode: RenderMode.platformView,
        ),
      );
      await tester.pumpWidget(view(a));
      await tester.pump();
      expect(created, 1);
      await tester.pumpWidget(view(b));
      creation.complete(9);
      await tester.pumpAndSettle();
      await tester.pump();
      expect(created, 1);
      expect(platform.attachedViewControllerIds, <int>[b.controllerId]);
    } finally {
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform_views,
        null,
      );
      debugDefaultTargetPlatformOverride = null;
    }
  });

  testWidgets('platform-view mode does not request a texture', (
    WidgetTester tester,
  ) async {
    final FeedController controller = await player.controllerFor('a');
    await tester.pumpWidget(
      MaterialApp(
        home: NativeVideoView(
          controller: controller,
          renderMode: RenderMode.platformView,
        ),
      ),
    );
    await tester.pump();

    expect(platform.attachedTextureControllerIds, isEmpty);
    expect(find.byType(Texture), findsNothing);
  });
}
