import 'dart:ui';
import 'package:flutter/material.dart';
import 'package:get/get.dart';
import 'package:google_fonts/google_fonts.dart';
import '../controllers/home_controller.dart';
import '../widgets/chat_drawer.dart';
import 'chat_view.dart';
import 'model_view.dart';
import 'server_view.dart';
import 'settings_view.dart';
import '../core/haptics.dart';

class HomeView extends GetView<HomeController> {
  const HomeView({super.key});

  static const _tabs = [
    _NavItem(
        icon: Icons.chat_bubble_outline_rounded,
        activeIcon: Icons.chat_bubble_rounded,
        label: 'Chat'),
    _NavItem(
        icon: Icons.layers_outlined,
        activeIcon: Icons.layers_rounded,
        label: 'Models'),
    _NavItem(
        icon: Icons.lan_outlined,
        activeIcon: Icons.lan_rounded,
        label: 'Server'),
    _NavItem(
        icon: Icons.settings_outlined,
        activeIcon: Icons.settings,
        label: 'Settings'),
  ];

  bool get _isWide {
    // Force bottom navbar for all layouts per user request
    return false;
  }

  @override
  Widget build(BuildContext context) {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    return Obx(() => Scaffold(
          key: controller.scaffoldKey,
          backgroundColor: isDark ? Colors.black : const Color(0xFFF2F2F7),
          drawer: const ChatDrawer(),
          drawerScrimColor: Colors.black.withValues(alpha: isDark ? 0.6 : 0.32),
          // Edge-swipe only where the sidebar makes sense.
          drawerEnableOpenDragGesture: controller.currentTab.value == 0,
          drawerEdgeDragWidth: 28,
          body: Obx(() {
            final content = IndexedStack(
              index: controller.currentTab.value,
              children: const [
                ChatView(),
                ModelView(),
                ServerView(),
                SettingsView()
              ],
            );
            if (_isWide) {
              return Row(children: [
                _buildSidebar(context, isDark),
                VerticalDivider(
                    width: 0.5,
                    thickness: 0.5,
                    color: isDark
                        ? Colors.white.withValues(alpha: 0.08)
                        : Colors.black.withValues(alpha: 0.08)),
                Expanded(child: content),
              ]);
            }
            return content;
          }),
          bottomNavigationBar:
              _isWide ? null : _buildBottomNav(context, isDark),
        ));
  }

  Widget _buildBottomNav(BuildContext context, bool isDark) {
    final accent = isDark ? const Color(0xFF0A84FF) : const Color(0xFF007AFF);
    final muted = isDark ? const Color(0xFF98989F) : const Color(0xFF6E6E73);
    final current = controller.currentTab.value;
    // Current iOS 26 Liquid Glass floating capsule tab bar.
    return Container(
      color: Colors.transparent,
      child: SafeArea(
        top: false,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 4, 16, 10),
          child: Container(
            height: 62,
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(32),
              boxShadow: [
                BoxShadow(
                  color: Colors.black.withValues(alpha: isDark ? 0.50 : 0.12),
                  blurRadius: 26,
                  offset: const Offset(0, 10),
                ),
              ],
            ),
            child: ClipRRect(
              borderRadius: BorderRadius.circular(32),
              child: BackdropFilter(
                filter: ImageFilter.blur(sigmaX: 28, sigmaY: 28),
                child: Container(
                  padding: const EdgeInsets.all(4),
                  decoration: BoxDecoration(
                    color: isDark
                        ? const Color(0xFF1C1C1E).withValues(alpha: 0.78)
                        : Colors.white.withValues(alpha: 0.80),
                    borderRadius: BorderRadius.circular(32),
                    border: Border.all(
                      color: isDark
                          ? Colors.white.withValues(alpha: 0.18)
                          : Colors.white.withValues(alpha: 0.90),
                      width: 0.8,
                    ),
                  ),
                  child: Row(children: [
                    for (var i = 0; i < _tabs.length; i++)
                      Expanded(
                        child: Semantics(
                          selected: current == i,
                          button: true,
                          label: _tabs[i].label,
                          child: GestureDetector(
                            behavior: HitTestBehavior.opaque,
                            onTap: () {
                              if (current != i) Haptics.selectionClick();
                              controller.changeTab(i);
                            },
                            child: AnimatedContainer(
                              duration: const Duration(milliseconds: 220),
                              curve: Curves.easeOutCubic,
                              decoration: BoxDecoration(
                                color: current == i
                                    ? (isDark
                                        ? Colors.white.withValues(alpha: 0.13)
                                        : Colors.black.withValues(alpha: 0.065))
                                    : Colors.transparent,
                                borderRadius: BorderRadius.circular(28),
                              ),
                              child: Column(
                                mainAxisAlignment: MainAxisAlignment.center,
                                children: [
                                  AnimatedSwitcher(
                                    duration: const Duration(milliseconds: 160),
                                    child: Icon(
                                      current == i
                                          ? _tabs[i].activeIcon
                                          : _tabs[i].icon,
                                      key: ValueKey(current == i),
                                      size: 22,
                                      color: current == i ? accent : muted,
                                    ),
                                  ),
                                  const SizedBox(height: 2),
                                  Text(_tabs[i].label,
                                      style: GoogleFonts.inter(
                                          fontSize: 10.5,
                                          letterSpacing: -0.05,
                                          fontWeight: current == i
                                              ? FontWeight.w600
                                              : FontWeight.w500,
                                          color: current == i ? accent : muted)),
                                ],
                              ),
                            ),
                          ),
                        ),
                      ),
                  ]),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildSidebar(BuildContext context, bool isDark) {
    final accent = isDark ? const Color(0xFF0A84FF) : const Color(0xFF007AFF);
    final muted = Theme.of(context).hintColor;

    return Container(
      width: 76,
      color: isDark ? Colors.black : Colors.white,
      child: Column(children: [
        // const SizedBox(height: 20),
        // Image.asset(
        //   'assets/icons/appicon.png',
        //   width: 40,
        //   height: 40,
        // ),
        // const SizedBox(height: 20),
        Expanded(child: Obx(() {
          final current = controller.currentTab.value;
          return ListView.builder(
            itemCount: _tabs.length,
            itemBuilder: (_, i) {
              final tab = _tabs[i];
              final sel = current == i;
              return Padding(
                padding:
                    const EdgeInsets.symmetric(horizontal: 10, vertical: 3),
                child: Material(
                  color:
                      sel ? accent.withValues(alpha: 0.12) : Colors.transparent,
                  borderRadius: BorderRadius.circular(12),
                  child: InkWell(
                    borderRadius: BorderRadius.circular(12),
                    onTap: () => controller.changeTab(i),
                    child: SizedBox(
                      height: 52,
                      child: Column(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            Icon(sel ? tab.activeIcon : tab.icon,
                                color: sel ? accent : muted, size: 20),
                            const SizedBox(height: 3),
                            Text(tab.label,
                                style: GoogleFonts.inter(
                                    fontSize: 10,
                                    fontWeight:
                                        sel ? FontWeight.w600 : FontWeight.w400,
                                    color: sel ? accent : muted)),
                          ]),
                    ),
                  ),
                ),
              );
            },
          );
        })),
        const SizedBox(height: 16),
      ]),
    );
  }
}

class _NavItem {
  final IconData icon;
  final IconData activeIcon;
  final String label;
  const _NavItem(
      {required this.icon, required this.activeIcon, required this.label});
}
