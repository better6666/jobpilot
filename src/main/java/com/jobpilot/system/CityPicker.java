package com.jobpilot.system;

import com.fasterxml.jackson.databind.JsonNode;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class CityPicker extends JButton {
    private List<String> choices = List.of();
    private List<String> selected = List.of();

    CityPicker() {
        setText("全国");
        setEnabled(false);
        addActionListener(event -> choose());
    }

    void load(JsonNode options, JsonNode config) {
        Map<String, String> names = new LinkedHashMap<>();
        Set<String> available = new LinkedHashSet<>();
        options.forEach(option -> {
            String name = option.path("name").asText("");
            names.put(option.path("code").asText(""), name);
            if (concrete(name)) available.add(name);
        });
        Set<String> saved = new LinkedHashSet<>();
        JsonNode cities = config.path("cities");
        if (cities.isArray()) cities.forEach(item -> saved.add(names.getOrDefault(item.asText(""), item.asText(""))));
        else {
            String legacy = config.path("city").asText("");
            saved.add(names.getOrDefault(legacy, legacy));
        }
        saved.removeIf(value -> !concrete(value));
        available.addAll(saved);
        selected = List.copyOf(saved);
        choices = List.copyOf(available);
        updateLabel();
        setEnabled(true);
    }

    List<String> selectedCities() {
        return selected;
    }

    private void choose() {
        Set<String> draft = new LinkedHashSet<>(selected);
        JPanel flags = new JPanel(new GridLayout(0, 3, 6, 2));
        JTextField search = new JTextField();
        JLabel count = new JLabel();
        Runnable refresh = () -> {
            flags.removeAll();
            String query = search.getText().strip();
            for (String city : choices) {
                if (!city.contains(query)) continue;
                JCheckBox choice = new JCheckBox(city, draft.contains(city));
                choice.addActionListener(event -> {
                    if (choice.isSelected()) draft.add(city);
                    else draft.remove(city);
                    count.setText(summary(draft));
                });
                flags.add(choice);
            }
            count.setText(summary(draft));
            flags.revalidate();
            flags.repaint();
        };
        search.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { refresh.run(); }
            @Override public void removeUpdate(DocumentEvent e) { refresh.run(); }
            @Override public void changedUpdate(DocumentEvent e) { refresh.run(); }
        });
        JButton clear = new JButton("选择全国");
        clear.addActionListener(event -> { draft.clear(); refresh.run(); });
        JPanel header = new JPanel(new BorderLayout(8, 0));
        JLabel searchLabel = new JLabel("搜索城市");
        searchLabel.setLabelFor(search);
        header.add(searchLabel, BorderLayout.WEST);
        header.add(search, BorderLayout.CENTER);
        header.add(clear, BorderLayout.EAST);
        JScrollPane scroll = new JScrollPane(flags);
        scroll.setPreferredSize(new Dimension(470, 264));
        JPanel dialog = new JPanel(new BorderLayout(0, 8));
        dialog.add(header, BorderLayout.NORTH);
        dialog.add(scroll, BorderLayout.CENTER);
        dialog.add(count, BorderLayout.SOUTH);
        refresh.run();
        if (JOptionPane.showConfirmDialog(this, dialog, "选择投递城市", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            selected = List.copyOf(draft);
            updateLabel();
        }
    }

    private void updateLabel() {
        setText(selected.isEmpty() ? "全国" : selected.size() > 2
                ? String.join("、", selected.subList(0, 2)) + " 等 " + selected.size() + " 城"
                : String.join("、", selected));
        setToolTipText(summary(selected));
    }

    private static String summary(java.util.Collection<String> cities) {
        return cities.isEmpty() ? "当前选择全国" : "已选 " + cities.size() + " 个城市";
    }

    private static boolean concrete(String city) {
        return !city.isBlank() && !Set.of("不限", "全国", "0").contains(city);
    }
}
