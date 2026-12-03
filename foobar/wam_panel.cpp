// "WAM Bridge" Default UI element: speaker volume slider and the WAM Bridge menu
// actions in one dockable panel. Plain Win32 on purpose - the SDK's
// ui_element_impl helpers need ATL.
//
// Never talks to the speaker itself. Levels go through the menu dispatcher
// (wam_control.h) and the panel reads back what the component already knows;
// its timer only looks at local state.

#include <windows.h>
#include <commctrl.h>
#include <mmsystem.h>
#include <objidl.h>

#include <foobar2000/SDK/foobar2000.h>
#include <foobar2000/SDK/coreDarkMode.h>

#include "wam_control.h"
#include "wam_settings.h"

#include <algorithm>
#include <array>
#include <string>
#include <utility>
#include <vector>

namespace {

constexpr wchar_t kPanelClass[] = L"WAMBridgeControlPanel";
constexpr UINT_PTR kRefreshTimer = 1;
constexpr UINT kRefreshIntervalMs = 300;
// While idle every level costs a control process and its connections to the
// speaker, so wheel, -/+ and drag send only once they settle.
constexpr UINT_PTR kCommitTimer = 2;
constexpr UINT kCommitDelayMs = 600;
constexpr UINT_PTR kSliderSubclass = 1;

// {6B0B7E0E-3E0F-4C57-9C4B-2D1B8F6A94C3}
constexpr GUID kPanelGuid = {
    0x6b0b7e0e,
    0x3e0f,
    0x4c57,
    {0x9c, 0x4b, 0x2d, 0x1b, 0x8f, 0x6a, 0x94, 0xc3},
};

enum PanelControlId {
    kSlider = 2001,
    kDown,
    kUp,
    kSafe,
    kMute,
    kStop,
    kSleep15,
    kSleep30,
    kSleep60,
    kSleepOff,
};

// The trackbar's own wheel handling moves a horizontal slider backwards
// (wheel up = quieter), so the wheel goes to the panel instead.
LRESULT CALLBACK slider_proc(
    HWND window,
    UINT message,
    WPARAM wParam,
    LPARAM lParam,
    UINT_PTR id,
    DWORD_PTR
) {
    if (message == WM_MOUSEWHEEL) {
        return SendMessageW(GetParent(window), message, wParam, lParam);
    }
    if (message == WM_NCDESTROY) {
        RemoveWindowSubclass(window, slider_proc, id);
    }
    return DefSubclassProc(window, message, wParam, lParam);
}

class WamPanel : public ui_element_instance {
public:
    explicit WamPanel(ui_element_instance_callback_ptr callback)
        : m_callback(std::move(callback)) {}

    ~WamPanel() {
        if (m_window != nullptr) DestroyWindow(m_window);
        if (m_background != nullptr) DeleteObject(m_background);
    }

    void create(HWND parent) {
        const auto instance = core_api::get_my_instance();
        register_class(instance);

        INITCOMMONCONTROLSEX controls{sizeof(controls), ICC_BAR_CLASSES};
        InitCommonControlsEx(&controls);

        CreateWindowExW(
            WS_EX_CONTROLPARENT,
            kPanelClass,
            L"",
            WS_CHILD | WS_VISIBLE | WS_CLIPCHILDREN,
            0,
            0,
            0,
            0,
            parent,
            nullptr,
            instance,
            this
        );
        if (m_window == nullptr) throw exception_win32(GetLastError());

        m_title = child(instance, L"STATIC", L"WAM", SS_CENTERIMAGE, 0);
        m_status = child(instance, L"STATIC", L"", SS_RIGHT | SS_CENTERIMAGE, 0);
        m_down = button(instance, L"-", kDown);
        m_slider = child(
            instance,
            TRACKBAR_CLASSW,
            L"",
            WS_TABSTOP | TBS_HORZ | TBS_NOTICKS,
            kSlider
        );
        m_up = button(instance, L"+", kUp);
        m_value = child(instance, L"STATIC", L"", SS_CENTER | SS_CENTERIMAGE, 0);
        m_safe = button(instance, L"Safe level", kSafe);
        m_mute = button(instance, L"Stop && mute", kMute);
        m_stop = button(instance, L"Emergency stop", kStop);
        m_sleepLabel = child(instance, L"STATIC", L"Sleep", SS_CENTERIMAGE, 0);
        m_sleep15 = button(instance, L"15m", kSleep15);
        m_sleep30 = button(instance, L"30m", kSleep30);
        m_sleep60 = button(instance, L"60m", kSleep60);
        m_sleepOff = button(instance, L"Off", kSleepOff);

        SetWindowSubclass(m_slider, slider_proc, kSliderSubclass, 0);
        SendMessageW(m_slider, TBM_SETPAGESIZE, 0, 1);

        m_dark.AddControls(m_window);
        apply_theme();
        reload_settings();
        refresh(true);
        SetTimer(m_window, kRefreshTimer, kRefreshIntervalMs, nullptr);
    }

    fb2k::hwnd_t get_wnd() override { return m_window; }

    void set_configuration(ui_element_config::ptr) override {}

    ui_element_config::ptr get_configuration() override {
        return ui_element_config::g_create_empty(kPanelGuid);
    }

    GUID get_guid() override { return kPanelGuid; }
    GUID get_subclass() override { return ui_element_subclass_utility; }

    ui_element_min_max_info get_min_max_info() override {
        ui_element_min_max_info info;
        info.m_min_height = static_cast<t_uint32>(m_row);
        info.m_min_width = static_cast<t_uint32>(m_row * 8);
        return info;
    }

    void notify(
        const GUID& what,
        t_size,
        const void*,
        t_size
    ) override {
        if (what == ui_element_notify_colors_changed ||
            what == ui_element_notify_font_changed) {
            apply_theme();
            layout();
            if (what == ui_element_notify_font_changed) {
                m_callback->on_min_max_info_change();
            }
        }
    }

private:
    static void register_class(HINSTANCE instance) {
        WNDCLASSEXW info{};
        info.cbSize = sizeof(info);
        if (GetClassInfoExW(instance, kPanelClass, &info)) return;
        info = {};
        info.cbSize = sizeof(info);
        info.lpfnWndProc = &WamPanel::window_proc;
        info.hInstance = instance;
        info.hCursor = LoadCursorW(nullptr, IDC_ARROW);
        info.lpszClassName = kPanelClass;
        RegisterClassExW(&info);
    }

    static LRESULT CALLBACK window_proc(
        HWND window,
        UINT message,
        WPARAM wParam,
        LPARAM lParam
    ) {
        if (message == WM_NCCREATE) {
            const auto params = reinterpret_cast<const CREATESTRUCTW*>(lParam);
            const auto self = static_cast<WamPanel*>(params->lpCreateParams);
            self->m_window = window;
            SetWindowLongPtrW(
                window,
                GWLP_USERDATA,
                reinterpret_cast<LONG_PTR>(self)
            );
        }
        const auto self = reinterpret_cast<WamPanel*>(
            GetWindowLongPtrW(window, GWLP_USERDATA)
        );
        if (self == nullptr) {
            return DefWindowProcW(window, message, wParam, lParam);
        }
        if (message == WM_NCDESTROY) {
            SetWindowLongPtrW(window, GWLP_USERDATA, 0);
            self->m_window = nullptr;
            return DefWindowProcW(window, message, wParam, lParam);
        }
        return self->handle(window, message, wParam, lParam);
    }

    LRESULT handle(HWND window, UINT message, WPARAM wParam, LPARAM lParam) {
        switch (message) {
        case WM_SIZE:
            layout();
            return 0;
        case WM_TIMER:
            if (wParam == kRefreshTimer) {
                reload_settings();
                refresh(false);
                return 0;
            }
            if (wParam == kCommitTimer && m_pending >= 0) {
                commit_pending();
                return 0;
            }
            break;
        case WM_DESTROY:
            KillTimer(window, kCommitTimer);
            KillTimer(window, kRefreshTimer);
            break;
        case WM_ERASEBKGND: {
            RECT client{};
            GetClientRect(window, &client);
            FillRect(reinterpret_cast<HDC>(wParam), &client, m_background);
            return 1;
        }
        case WM_CTLCOLORSTATIC:
        case WM_CTLCOLORBTN: {
            const auto context = reinterpret_cast<HDC>(wParam);
            SetTextColor(context, m_textColor);
            SetBkColor(context, m_backgroundColor);
            return reinterpret_cast<LRESULT>(m_background);
        }
        case WM_HSCROLL:
            if (reinterpret_cast<HWND>(lParam) == m_slider) {
                on_slider(LOWORD(wParam));
                return 0;
            }
            break;
        case WM_MOUSEWHEEL:
            on_wheel(GET_WHEEL_DELTA_WPARAM(wParam));
            return 0;
        case WM_COMMAND:
            if (HIWORD(wParam) == BN_CLICKED) {
                on_button(LOWORD(wParam));
                return 0;
            }
            break;
        default:
            break;
        }
        return DefWindowProcW(window, message, wParam, lParam);
    }

    HWND child(
        HINSTANCE instance,
        const wchar_t* windowClass,
        const wchar_t* text,
        DWORD style,
        int id
    ) {
        return CreateWindowExW(
            0,
            windowClass,
            text,
            WS_CHILD | WS_VISIBLE | style,
            0,
            0,
            0,
            0,
            m_window,
            reinterpret_cast<HMENU>(static_cast<INT_PTR>(id)),
            instance,
            nullptr
        );
    }

    HWND button(HINSTANCE instance, const wchar_t* text, int id) {
        return child(instance, L"BUTTON", text, WS_TABSTOP | BS_PUSHBUTTON, id);
    }

    std::vector<HWND> children() const {
        return {m_title, m_status, m_down, m_slider, m_up, m_value, m_safe,
                m_mute, m_stop, m_sleepLabel, m_sleep15, m_sleep30, m_sleep60,
                m_sleepOff};
    }

    void apply_theme() {
        m_backgroundColor = m_callback->query_std_color(ui_color_background);
        m_textColor = m_callback->query_std_color(ui_color_text);
        if (m_background != nullptr) DeleteObject(m_background);
        m_background = CreateSolidBrush(m_backgroundColor);
        m_font = m_callback->query_font_ex(ui_font_default);
        if (m_font == nullptr) {
            m_font = static_cast<HFONT>(GetStockObject(DEFAULT_GUI_FONT));
        }
        for (const HWND control : children()) {
            SendMessageW(
                control,
                WM_SETFONT,
                reinterpret_cast<WPARAM>(m_font),
                TRUE
            );
        }
        // Every measurement below derives from the font, which also covers DPI.
        const HDC context = GetDC(m_window);
        if (context != nullptr) {
            const HGDIOBJ previous = SelectObject(context, m_font);
            TEXTMETRICW metrics{};
            if (GetTextMetricsW(context, &metrics)) {
                m_row = metrics.tmHeight + metrics.tmHeight * 3 / 4;
            }
            SelectObject(context, previous);
            ReleaseDC(m_window, context);
        }
        RedrawWindow(
            m_window,
            nullptr,
            nullptr,
            RDW_INVALIDATE | RDW_ERASE | RDW_ALLCHILDREN
        );
    }

    int text_width(const wchar_t* text) const {
        const HDC context = GetDC(m_window);
        if (context == nullptr) return m_row * 3;
        const HGDIOBJ previous = SelectObject(context, m_font);
        SIZE size{};
        GetTextExtentPoint32W(context, text, lstrlenW(text), &size);
        SelectObject(context, previous);
        ReleaseDC(m_window, context);
        return size.cx;
    }

    int width_of(HWND control) const {
        wchar_t text[64]{};
        GetWindowTextW(control, text, 64);
        return text_width(text) + m_row;
    }

    void place(HWND control, int x, int y, int width, int height) {
        MoveWindow(control, x, y, (std::max)(0, width), height, TRUE);
        ShowWindow(control, SW_SHOWNA);
    }

    void layout() {
        if (m_window == nullptr || m_sleepOff == nullptr) return;
        RECT client{};
        GetClientRect(m_window, &client);
        if (!layout_full(client.right, client.bottom)) {
            layout_compact(client.right, client.bottom);
        }
        refresh(true);
        InvalidateRect(m_window, nullptr, TRUE);
    }

    // One strip: label, slider, level, then as many buttons as still leave a
    // usable slider. Emergency stop is the last one to be dropped.
    void layout_compact(int width, int height) {
        m_valueInHeader = false;
        SetWindowTextW(m_title, L"WAM");
        ShowWindow(m_status, SW_HIDE);
        hide_sleep_row();
        const int gap = m_row / 4;
        const int rowHeight = (std::min)(m_row, height);
        const int y = (height - rowHeight) / 2;
        const int title = text_width(L"WAM") + gap;
        const int value = text_width(L"30 / 30") + gap;
        const int fixed = title + value + 2 * m_row + 6 * gap;
        int spare = width - fixed - m_row * 5;
        const auto fits = [&](HWND control) {
            const int needed = width_of(control) + gap;
            if (needed > spare) return false;
            spare -= needed;
            return true;
        };
        const bool showStop = fits(m_stop);
        const bool showSafe = showStop && fits(m_safe);
        const bool showMute = showSafe && fits(m_mute);

        int right = width - gap;
        const auto from_right = [&](HWND control, bool visible) {
            if (!visible) {
                ShowWindow(control, SW_HIDE);
                return;
            }
            const int size = width_of(control);
            right -= size;
            place(control, right, y, size, rowHeight);
            right -= gap;
        };
        from_right(m_stop, showStop);
        from_right(m_mute, showMute);
        from_right(m_safe, showSafe);

        place(m_title, gap, y, title, rowHeight);
        int x = gap + title + gap;
        place(m_down, x, y, m_row, rowHeight);
        x += m_row + gap;
        const int slider = right - x - m_row - value - 2 * gap;
        place(m_slider, x, y, slider, rowHeight);
        x += (std::max)(0, slider) + gap;
        place(m_up, x, y, m_row, rowHeight);
        x += m_row + gap;
        place(m_value, x, y, value, rowHeight);
    }

    int flow_height(const std::array<int, 3>& sizes, int width) const {
        const int gap = m_row / 4;
        int x = gap;
        int rows = 1;
        for (const int size : sizes) {
            if (x > gap && x + size > width - gap) {
                x = gap;
                ++rows;
            }
            x += size + gap;
        }
        return rows * m_row + (rows - 1) * gap;
    }

    void hide_sleep_row() {
        for (const HWND hidden :
             {m_sleepLabel, m_sleep15, m_sleep30, m_sleep60, m_sleepOff}) {
            ShowWindow(hidden, SW_HIDE);
        }
    }

    // Four equal buttons that never wrap; the label goes first when narrow.
    void place_sleep_row(int y, int inner) {
        const int gap = m_row / 4;
        int x = gap;
        const int label = text_width(L"88 min") + gap;
        int size = (inner - label - 4 * gap) / 4;
        if (size >= text_width(L"60m") + gap) {
            place(m_sleepLabel, x, y, label, m_row);
            x += label + gap;
        } else {
            ShowWindow(m_sleepLabel, SW_HIDE);
            size = (inner - 3 * gap) / 4;
        }
        for (const HWND control :
             {m_sleep15, m_sleep30, m_sleep60, m_sleepOff}) {
            place(control, x, y, size, m_row);
            x += size + gap;
        }
    }

    // False, placing nothing, unless slider and actions fit whole. The sleep
    // row and then the header join as height allows.
    bool layout_full(int width, int height) {
        const int gap = m_row / 4;
        const int inner = width - 2 * gap;
        const std::array<int, 3> actions{
            width_of(m_safe), width_of(m_mute), width_of(m_stop)};
        int spare = height - (m_row + 4 * gap + flow_height(actions, width));
        if (spare < 0) return false;
        const bool timer = spare >= m_row + gap;
        if (timer) spare -= m_row + gap;
        const bool header = spare >= m_row + gap;

        // The level heads the panel when there is room, leaving the slider its
        // whole row; otherwise it sits beside the slider.
        m_valueInHeader = header;
        ShowWindow(m_title, SW_HIDE);
        int y = gap;
        if (header) {
            const int title = text_width(L"Volume 30 / 30") + gap;
            place(m_value, gap, y, title, m_row);
            place(m_status, gap + title, y, inner - title, m_row);
            y += m_row + gap;
        } else {
            ShowWindow(m_status, SW_HIDE);
        }

        const int value = header ? 0 : text_width(L"30 / 30") + 2 * gap;
        const int slider = inner - 2 * m_row - value - 2 * gap;
        int x = gap;
        place(m_down, x, y, m_row, m_row);
        x += m_row + gap;
        place(m_slider, x, y, slider, m_row);
        x += (std::max)(0, slider) + gap;
        place(m_up, x, y, m_row, m_row);
        x += m_row + gap;
        if (!header) place(m_value, x, y, value - gap, m_row);
        y += m_row + 2 * gap;

        x = gap;
        const auto flow = [&](HWND control, int size) {
            if (x > gap && x + size > width - gap) {
                x = gap;
                y += m_row + gap;
            }
            place(control, x, y, (std::min)(size, inner), m_row);
            x += size + gap;
        };
        flow(m_safe, actions[0]);
        flow(m_mute, actions[1]);
        flow(m_stop, actions[2]);
        if (timer) {
            place_sleep_row(y + m_row + gap, inner);
        } else {
            hide_sleep_row();
        }
        return true;
    }

    // Re-read only when the INI changes: loading it reports invalid entries to
    // the console, which a timer must not repeat.
    void reload_settings() {
        WIN32_FILE_ATTRIBUTE_DATA data{};
        const auto path = wam_settings::config_path();
        FILETIME written{};
        if (GetFileAttributesExW(path.c_str(), GetFileExInfoStandard, &data)) {
            written = data.ftLastWriteTime;
        }
        if (m_settingsLoaded && CompareFileTime(&written, &m_settingsTime) == 0) {
            return;
        }
        const auto values = wam_settings::load_effective_values();
        // Also catches an INI edited by hand.
        if (m_settingsLoaded && values.device != m_device) {
            cancel_pending();
            wam::forget_speaker_level();
        }
        m_settingsLoaded = true;
        m_settingsTime = written;
        // The speaker's own scale. A routed foobar slider cannot go past
        // volume_max and writes that back, so the panel shares its ceiling.
        m_max = values.hardwareVolume ? values.volumeMax
                                      : wam_settings::kMaximumRawVolume;
        m_device = values.device;
        SendMessageW(m_slider, TBM_SETRANGE, TRUE, MAKELPARAM(0, m_max));
        m_dirty = true;
    }

    // The level being shown: one still settling and not voided since, else the
    // last known one.
    int current_step() const {
        return m_pending >= 0 && m_pendingStops == wam::stop_count()
            ? m_pending
            : wam::known_speaker_step();
    }

    // Idle goes through wambridge-control and connected over the helper. In
    // the other states a level would need a second connection beside it.
    static bool accepts_levels(wam::HelperState state) {
        return state == wam::HelperState::idle ||
            state == wam::HelperState::connected;
    }

    static const wchar_t* state_text(wam::HelperState state) {
        switch (state) {
        case wam::HelperState::idle: return L"idle";
        case wam::HelperState::starting: return L"starting\u2026";
        case wam::HelperState::connected: return L"playing";
        case wam::HelperState::lost: return L"no control channel";
        }
        return L"";
    }

    void refresh(bool force) {
        const auto state = wam::helper_state();
        const int step = current_step();
        const int minutes = (wam::sleep_seconds_left() + 59) / 60;
        if (!force && !m_dirty && state == m_state && step == m_step &&
            minutes == m_sleepMinutes) {
            return;
        }
        m_dirty = false;
        m_state = state;
        m_step = step;
        m_sleepMinutes = minutes;

        const bool levels = accepts_levels(state);
        EnableWindow(m_slider, levels);
        EnableWindow(m_safe, levels);
        for (const HWND control :
             {m_sleep15, m_sleep30, m_sleep60, m_sleepOff}) {
            EnableWindow(control, levels);
        }
        // Without a known level -/+ are the menu commands, which spawn a
        // process: fine only while nothing is playing.
        const bool steps =
            levels && (step >= 0 || state == wam::HelperState::idle);
        EnableWindow(m_down, steps);
        EnableWindow(m_up, steps);

        // An unknown level leaves the thumb alone: at zero it would read as
        // silence.
        if (!m_dragging && step >= 0) {
            m_shownPosition = (std::min)(step, m_max);
            SendMessageW(m_slider, TBM_SETPOS, TRUE, m_shownPosition);
        }
        std::wstring value = step < 0 ? L"\u2013" : std::to_wstring(step);
        value += L" / " + std::to_wstring(m_max);
        if (m_valueInHeader) value.insert(0, L"Volume ");
        SetWindowTextW(m_value, value.c_str());

        const std::wstring sleep = minutes > 0
            ? std::to_wstring(minutes) + L" min"
            : std::wstring{L"Sleep"};
        SetWindowTextW(m_sleepLabel, sleep.c_str());

        const std::wstring status = m_device + L" \u00B7 " + state_text(state);
        SetWindowTextW(m_status, status.c_str());
    }

    void apply_step(int step) {
        const auto state = wam::helper_state();
        if (!accepts_levels(state)) return;
        if (state == wam::HelperState::idle) {
            m_pending = step;
            m_pendingStops = wam::stop_count();
            SetTimer(m_window, kCommitTimer, kCommitDelayMs, nullptr);
            refresh(true);
            return;
        }
        commit(step);
    }

    void cancel_pending() {
        m_pending = -1;
        KillTimer(m_window, kCommitTimer);
    }

    void commit_pending() {
        if (m_pending < 0) return;
        // Overtaken by a stop, or by a helper: only an idle level waits, and
        // delivered after a capped start it could exceed start_volume_max.
        if (m_pendingStops != wam::stop_count() ||
            wam::helper_state() != wam::HelperState::idle) {
            cancel_pending();
            refresh(true);
            return;
        }
        commit(m_pending);
    }

    void commit(int step) {
        cancel_pending();
        // The state can change between the caller's look and this one.
        if (!accepts_levels(wam::helper_state())) {
            refresh(true);
            return;
        }
        // With hardware_volume on, foobar's slider is what the next helper
        // restart restores, so it has to follow.
        wam::follow_panel_step(step);
        wam::request_volume_step(step);
        refresh(true);
    }

    void on_slider(int code) {
        if (code == TB_ENDTRACK) {
            m_dragging = false;
            commit_pending();
            refresh(true);
            return;
        }
        m_dragging = code == TB_THUMBTRACK;
        const int position =
            static_cast<int>(SendMessageW(m_slider, TBM_GETPOS, 0, 0));
        // With the level unknown the thumb says nothing, so choosing zero is
        // still a choice. Only zero: any other resting place could be louder
        // than the speaker.
        if (position == m_shownPosition &&
            (position != 0 || current_step() >= 0)) {
            return;
        }
        m_shownPosition = position;
        apply_step(position);
    }

    // Never moves against the direction asked for: a speaker already above the
    // ceiling is not turned down by "louder".
    void move_by(int step, int delta) {
        const int target = delta > 0
            ? (std::max)(step, (std::min)(step + delta, m_max))
            : (std::max)(0, step + delta);
        if (target != step) apply_step(target);
    }

    void on_wheel(int delta) {
        m_wheel += delta;
        const int notches = m_wheel / WHEEL_DELTA;
        m_wheel %= WHEEL_DELTA;
        const int step = current_step();
        // A scroll is too easy to do by accident to move an unknown level.
        if (notches == 0 || step < 0) return;
        move_by(step, notches);
    }

    // Relative to the last known level so that it travels over the running
    // helper. Without one, the menu command reads the speaker first.
    void step_by(int delta) {
        const int step = current_step();
        if (step >= 0) {
            move_by(step, delta);
        } else if (wam::helper_state() == wam::HelperState::idle) {
            wam::run_command(
                delta > 0 ? wam::Command::volume_up : wam::Command::volume_down
            );
        }
    }

    // The configured safe level, held to the ceiling the slider can show.
    void apply_safe_level() {
        if (!accepts_levels(wam::helper_state())) return;
        commit((std::min)(wam::safe_volume_step(), m_max));
    }

    // A level still settling must not land after a stop.
    void run_stop(wam::Command command) {
        cancel_pending();
        wam::run_command(command);
    }

    void on_button(int id) {
        switch (id) {
        case kDown:
            step_by(-1);
            break;
        case kUp:
            step_by(1);
            break;
        case kSafe:
            apply_safe_level();
            break;
        case kMute:
            run_stop(wam::Command::stop_and_mute);
            break;
        case kStop:
            run_stop(wam::Command::emergency_stop);
            break;
        case kSleep15:
            wam::set_sleep_timer(15 * 60);
            break;
        case kSleep30:
            wam::set_sleep_timer(30 * 60);
            break;
        case kSleep60:
            wam::set_sleep_timer(60 * 60);
            break;
        case kSleepOff:
            wam::set_sleep_timer(0);
            break;
        default:
            break;
        }
    }

    ui_element_instance_callback_ptr m_callback;
    fb2k::CCoreDarkModeHooks m_dark;
    HWND m_window = nullptr;
    HWND m_title = nullptr;
    HWND m_status = nullptr;
    HWND m_down = nullptr;
    HWND m_slider = nullptr;
    HWND m_up = nullptr;
    HWND m_value = nullptr;
    HWND m_safe = nullptr;
    HWND m_mute = nullptr;
    HWND m_stop = nullptr;
    HWND m_sleepLabel = nullptr;
    HWND m_sleep15 = nullptr;
    HWND m_sleep30 = nullptr;
    HWND m_sleep60 = nullptr;
    HWND m_sleepOff = nullptr;
    HFONT m_font = nullptr;
    HBRUSH m_background = nullptr;
    COLORREF m_backgroundColor = 0;
    COLORREF m_textColor = 0;
    int m_row = 24;

    std::wstring m_device;
    FILETIME m_settingsTime{};
    bool m_settingsLoaded = false;
    bool m_dirty = true;
    bool m_dragging = false;
    wam::HelperState m_state = wam::HelperState::idle;
    int m_max = wam_settings::kMaximumRawVolume;
    int m_sleepMinutes = 0;
    bool m_valueInHeader = false;
    int m_step = -1;
    int m_shownPosition = 0;
    int m_pending = -1;
    unsigned m_pendingStops = 0;
    int m_wheel = 0;
};

class WamPanelElement : public ui_element {
public:
    GUID get_guid() override { return kPanelGuid; }
    GUID get_subclass() override { return ui_element_subclass_utility; }
    void get_name(pfc::string_base& out) override { out = "WAM Bridge"; }

    bool get_description(pfc::string_base& out) override {
        out = "Samsung WAM speaker volume and WAM Bridge actions.";
        return true;
    }

    ui_element_instance_ptr instantiate(
        fb2k::hwnd_t parent,
        ui_element_config::ptr,
        ui_element_instance_callback_ptr callback
    ) override {
        service_ptr_t<WamPanel> panel =
            new service_impl_t<WamPanel>(std::move(callback));
        panel->create(parent);
        return panel;
    }

    ui_element_config::ptr get_default_configuration() override {
        return ui_element_config::g_create_empty(kPanelGuid);
    }

    ui_element_children_enumerator_ptr enumerate_children(
        ui_element_config::ptr
    ) override {
        return nullptr;
    }
};

service_factory_single_t<WamPanelElement> g_wamPanelElement;

}  // namespace
