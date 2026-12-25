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

## Решение модуля

Не привязываться к конкретному аниматору (их несколько, и состав участников зависит от
режима/страницы), а измерять фактическое относительное смещение:

1. Хук `OplusQsBaseToggleSliderLayout.onAttachedToWindow` - вешаем
   `ViewTreeObserver.OnPreDrawListener` на пилюлю (кадр перед отрисовкой).
2. В pre-draw:
   `icon = sum(translationX/Y) от toggleView до пилюли`,
   `fill = sum(...) от seekbar до пилюли`,
   `offset = icon - fill`.
   Если пилюля целиком сдвинулась - обе суммы равны, offset = 0 (заливка уже едет).
   Если сдвинулась только иконка - offset равен её сдвигу.
3. Хуки `drawActiveTrack` / `drawActiveMixColorTrack`: перед отрисовкой
   `canvas.save()`, `clipPath` по скруглённому прямоугольнику фона пилюли
   (`getBackgroundRect()`/`getBackgroundRadius()`), `canvas.translate(offset)`,
   после - `canvas.restore()`. Фон рисуется отдельно в `onDraw` и не двигается.

Ограничение: если в прошивке иконка «плавает» не через translation, а, например,
через scale/alpha, модуль заливку не сдвинет. Проверять в logcat по тегу `QsFloat`
(смещения заметнее 0.5 px пишутся не чаще 2 раз/сек).
