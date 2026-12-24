package com.particlesdevs.photoncamera.ui.settings.custompreferences;

import android.content.Context;
import android.text.InputFilter;
import android.text.SpannableStringBuilder;
import android.util.AttributeSet;
import android.view.View;
import android.widget.CheckBox;
import android.widget.Toast;

import androidx.preference.EditTextPreference;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.settings.BackupRestoreUtil.Section;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.EnumSet;
import java.util.Locale;

public class BackupPreferences extends EditTextPreference {
    private final EnumSet<Section> sections = EnumSet.noneOf(Section.class);

    public BackupPreferences(Context context, AttributeSet attributeSet) {
        super(context, attributeSet);
        setPersistent(false);
        setDialogLayoutResource(R.layout.dialog_backup);
        setOnBindEditTextListener(editText -> {
            View options = (View) editText.getParent();
            sections.clear();
            bind(options, R.id.export_tunable, Section.TUNABLE);
            bind(options, R.id.export_settings, Section.SETTINGS);
            bind(options, R.id.export_per_lens, Section.PER_LENS);
            bind(options, R.id.export_noise_model, Section.NOISE_MODEL);
            editText.setText(getContext().getString(R.string.backup_file_name,
                    new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())));
            editText.setFilters(new InputFilter[]{textInputFilter});

        });
    }

    private void bind(View options, int id, Section section) {
        CheckBox box = options.findViewById(id);
        if (box.isChecked()) sections.add(section);
        box.setOnCheckedChangeListener((button, checked) -> {
            if (checked) sections.add(section);
            else sections.remove(section);
        });
    }

    public EnumSet<Section> selectedSections() {
        return sections.clone();
    }

    private final InputFilter textInputFilter = (source, start, end, dest, dstart, dend) -> {
        if (source instanceof SpannableStringBuilder) {
            SpannableStringBuilder sourceAsSpannableBuilder = (SpannableStringBuilder) source;
            for (int i = end - 1; i >= start; i--) {
                char currentChar = source.charAt(i);
                if (!isAcceptedCharacter(currentChar)) {
                    showInvalidCharacter(currentChar);
                    sourceAsSpannableBuilder.delete(i, i + 1);
                }
            }
            return source;
        } else {
            StringBuilder filteredStringBuilder = new StringBuilder();
            for (int i = start; i < end; i++) {
                char currentChar = source.charAt(i);
                if (isAcceptedCharacter(currentChar)) {
                    filteredStringBuilder.append(currentChar);
                } else {
                    showInvalidCharacter(currentChar);
                }
            }
            return filteredStringBuilder.toString();
        }
    };

    private void showInvalidCharacter(char character) {
        Toast.makeText(getContext(), getContext().getString(R.string.settings_backup_invalid_char, character),
                Toast.LENGTH_SHORT).show();
    }

    boolean isAcceptedCharacter(char character) {
        return Character.isLetterOrDigit(character) || character == '_';
    }
}

