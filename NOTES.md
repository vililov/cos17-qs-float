# Заметки по реверсу ColorOS 17 SystemUI (пилюля яркости/громкости)

Источник: `SystemUI.apk` из `system_ext` прошивки CPH2645_17.0.0.105
(получен из `ota_full.zip` через payload-dumper-go), декомпиляция jadx.
Номера классов и методов могут не совпасть с другой версией прошивки.

> Вайбкод-заметки: собраны агентом OpenCode по ходу работы, возможны неточности.

## Иерархия пилюли

- `res/layout/oplus_qs_brightness_volume_layout.xml` -
  `com.oplus.systemui.plugins.qs.widget.OplusQsBrightnessVolumeLayout`
  (id `qs_brightness_volume_layout`), внутри два include:
  - `oplus_qs_brightness_layout.xml` -> `OplusQsToggleSliderLayout` (id `brightness_slider`)
    с `toggleViewLayout = oplus_qs_brightness_toggle_view.xml`;
  - `oplus_qs_volume_layout.xml` -> `OplusQsToggleSliderLayout` (id `qs_volume_slider_layout`)
    с `toggleViewLayout = oplus_qs_volume_toggle_view.xml`.
- `OplusQsToggleSliderLayout` наследуется от
  `com.oplus.systemui.qs.base.seek.OplusQsBaseToggleSliderLayout` (FrameLayout).
  В конструкторе базы: `View.inflate(R.layout.qs_toggle_slider_container_layout, this)`
  (там `OplusQsVerticalSeekBar`, id `vertical_seekbar`) и `addView(toggleView)`.
- Иконка яркости: `com.oplus.systemui.qs.base.seek.ClipBrightnessView`.
- Иконка громкости: `com.oplus.systemui.plugins.qs.widget.OplusQsVolumeIconView`.
- Заливка рисуется самим сикбаром:
  - `COUIVerticalSeekBar.drawActiveTrack(Canvas)` - обычная тема;
  - `OplusQsVerticalSeekBar.drawActiveMixColorTrack(Canvas)` - mix-color режим
    (по умолчанию без глобальной темы), фон и активный трек рисуются вручную.

## Горизонтальный свайп центр управления <-> шторка

- `com.oplus.systemui.separate.OplusPanelViewPagerController` -
  прокрутка панелей, `setTranslationXForScrollX` двигает `NotificationPanelView` и QS-панель.
- `com.oplus.systemui.separate.HorizontalProgressiveAnimController` и библиотека
  `com.coui.animatekit.progressive.HorizontalProgressiveAnimHelper` -
  «прогрессивная» анимация: зарегистрированным вьюхам (тайлы, quick entrance,
  bottom area, status bar) выставляется `translationX` с параллакс-кривой.
  `ProgressiveAnimationController.applyUnifiedTranslationX/applyViewTranslationX`
  делают `view.setTranslationX(...)` и дергают колбэк
  `OplusPanelViewPagerController$$ExternalSyntheticLambda0`.
- Отдельные иконки внутри пилюли могут двигаться независимо от сикбара (иконка
  зарегистрирована как участник, а заливка рисуется вьюхой на месте) - отсюда эффект
  «плавают иконки, а столбики стоят».

## Ловушка с classloader (Vector 2.2)

После перезагрузки телефона Vector стал отдавать legacy-модулям classloader,
который не видит классы самого SystemUI: у всех модулей
`ClassNotFoundException` даже на `com.android.systemui.statusbar.phone.ScrimController`,
хотя классы есть в APK. `lpparam.classLoader` в этом состоянии бесполезен.

Обход: вообще не искать классы хоста по имени. Хукаем `View.onAttachedToWindow`
(framework-класс из boot-classpath), по имени класса в иерархии узнаём пилюлю,
а остальные классы (`OplusQsVerticalSeekBar`, `COUIVerticalSeekBar`) берём у живых
экземпляров (`slider.getClass()` и его superclass) и хукаем через
`XposedBridge.hookMethod(Method, ...)`.

## Решение модуля

Не привязываться к конкретному аниматору, а гнать «жидкость» от фактического
движения пилюли:

1. В pre-draw каждый кадр берём `getLocationInWindow` пилюли, считаем скорость
   и кормим пружину (`LAG_S`, `SPRING`, `DAMPING`), получаем смещение жидкости.
2. Хуки `drawActiveTrack` / `drawActiveMixColorTrack`: перед отрисовкой
   `canvas.save()`, `clipPath` по скруглённому фону пилюли, затем `clipPath`
   по синусоиде у `mProgressRect.top` (0.5 волны, амплитуда из пружины),
   после - `canvas.restore()`. Колонка и фон не двигаются, волнуется только
   поверхность.

Что не сработало: anti-aliased маска через `saveLayer` + `PorterDuff.DST_OUT`
(хук вызывается, но заливка не меняется - похоже, blur-drawable игнорирует
xfermode слоя). Поэтому край волны обрезан жёстко (без AA), хотя шаг выборки 1 px.

Ограничение: если пилюля не двигается, волна затухает; амплитуду видно
в logcat по тегу `QsFloat`.
