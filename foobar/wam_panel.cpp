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
#include <string>
#include <utility>
#include <vector>

namespace {

constexpr wchar_t kPanelClass[] = L"WAMBridgeControlPanel";
constexpr UINT_PTR kRefreshTimer = 1;
constexpr UINT kRefreshIntervalMs = 300;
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
    kSleepStart,
    kSleepCancel,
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
        m_down = button(instance, L"−", kDown);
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
        m_sleepLabel =
            child(instance, L"STATIC", L"Sleep timer", SS_CENTERIMAGE, 0);
        m_sleepStart = button(instance, L"Start", kSleepStart);
        m_sleepCancel = button(instance, L"Cancel", kSleepCancel);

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
            break;
        case WM_DESTROY:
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
                m_mute, m_stop, m_sleepLabel, m_sleepStart, m_sleepCancel};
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
        if (m_window == nullptr || m_sleepCancel == nullptr) return;
        RECT client{};
        GetClientRect(m_window, &client);
        if (client.bottom >= m_row * 3) {
            layout_full(client.right);
        } else {
            layout_compact(client.right, client.bottom);
        }
        InvalidateRect(m_window, nullptr, TRUE);
    }

    // One strip: label, slider, level, then as many buttons as still leave a
    // usable slider. Emergency stop is the last one to be dropped.
    void layout_compact(int width, int height) {
        SetWindowTextW(m_title, L"WAM");
        for (const HWND hidden :
             {m_status, m_sleepLabel, m_sleepStart, m_sleepCancel}) {
            ShowWindow(hidden, SW_HIDE);
        }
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

    void layout_full(int width) {
        SetWindowTextW(m_title, L"WAM Bridge");
        const int gap = m_row / 4;
        const int inner = width - 2 * gap;
        int y = gap;

        const int title = text_width(L"WAM Bridge") + gap;
        place(m_title, gap, y, title, m_row);
        place(m_status, gap + title, y, inner - title, m_row);
        y += m_row + gap;

        const int value = text_width(L"30 / 30") + gap;
        const int slider = inner - 2 * m_row - value - 3 * gap;
        int x = gap;
        place(m_down, x, y, m_row, m_row);
        x += m_row + gap;
        place(m_slider, x, y, slider, m_row);
        x += (std::max)(0, slider) + gap;
        place(m_up, x, y, m_row, m_row);
        x += m_row + gap;
        place(m_value, x, y, value, m_row);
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
        flow(m_safe, width_of(m_safe));
        flow(m_mute, width_of(m_mute));
        flow(m_stop, width_of(m_stop));
        x = gap;
        y += m_row + 2 * gap;
        flow(m_sleepLabel, text_width(L"Sleep timer") + gap);
        flow(m_sleepStart, width_of(m_sleepStart));
        flow(m_sleepCancel, width_of(m_sleepCancel));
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
        m_settingsLoaded = true;
        m_settingsTime = written;
        m_max = values.volumeMax;
        m_device = values.device;
        SendMessageW(m_slider, TBM_SETRANGE, TRUE, MAKELPARAM(0, m_max));
        m_dirty = true;
    }

    void refresh(bool force) {
        const auto state = wam::helper_state();
        const int step = wam::known_speaker_step();
        if (!force && !m_dirty && state == m_state && step == m_step) return;
        m_dirty = false;
        m_state = state;
        m_step = step;

        // Between process start and control channel a level has no safe route:
        // it would spawn a second connection to the speaker beside the helper.
        const BOOL usable = state != wam::HelperState::starting;
        for (const HWND control : {m_slider, m_down, m_up, m_safe}) {
            EnableWindow(control, usable);
        }

        if (!m_dragging) {
            m_shownPosition = std::clamp(step, 0, m_max);
            SendMessageW(m_slider, TBM_SETPOS, TRUE, m_shownPosition);
        }
        std::wstring value = step < 0 ? L"–" : std::to_wstring(step);
        value += L" / " + std::to_wstring(m_max);
        SetWindowTextW(m_value, value.c_str());

        std::wstring status = m_device + L" · ";
        status += state == wam::HelperState::connected ? L"playing"
            : state == wam::HelperState::starting ? L"starting…"
                                                  : L"idle";
        SetWindowTextW(m_status, status.c_str());
    }

    void apply_step(int step) {
        if (wam::helper_state() == wam::HelperState::starting) return;
        // With hardware_volume on, foobar's slider is what the next helper
        // restart restores, so it has to follow.
        wam::follow_panel_step(step);
        wam::request_volume_step(step);
        refresh(true);
    }

    void on_slider(int code) {
        if (code == TB_ENDTRACK) {
            m_dragging = false;
            refresh(true);
            return;
        }
        m_dragging = code == TB_THUMBTRACK;
        const int position =
            static_cast<int>(SendMessageW(m_slider, TBM_GETPOS, 0, 0));
        if (position == m_shownPosition) return;
        m_shownPosition = position;
        apply_step(position);
    }

    void on_wheel(int delta) {
        m_wheel += delta;
        const int notches = m_wheel / WHEEL_DELTA;
        m_wheel %= WHEEL_DELTA;
        const int step = wam::known_speaker_step();
        // A scroll is too easy to do by accident to move an unknown level.
        if (notches == 0 || step < 0) return;
        apply_step(std::clamp(step + notches, 0, m_max));
    }

    // Relative to the last known level so that it travels over the running
    // helper. Without one, the menu command reads the speaker first.
    void step_by(int delta) {
        const int step = wam::known_speaker_step();
        if (step < 0) {
            wam::run_command(
                delta > 0 ? wam::Command::volume_up : wam::Command::volume_down
            );
            return;
        }
        apply_step(std::clamp(step + delta, 0, m_max));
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
            apply_step(wam::safe_volume_step());
            break;
        case kMute:
            wam::run_command(wam::Command::stop_and_mute);
            break;
        case kStop:
            wam::run_command(wam::Command::emergency_stop);
            break;
        case kSleepStart:
            wam::run_command(wam::Command::start_sleep_timer);
            break;
        case kSleepCancel:
            wam::run_command(wam::Command::cancel_sleep_timer);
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
    HWND m_sleepStart = nullptr;
    HWND m_sleepCancel = nullptr;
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
    int m_max = wam_settings::kDefaultVolumeMax;
    int m_step = -1;
    int m_shownPosition = 0;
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
