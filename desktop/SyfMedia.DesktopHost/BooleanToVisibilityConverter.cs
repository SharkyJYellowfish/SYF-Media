using System.Globalization;
using System.Windows;
using System.Windows.Data;

namespace SyfMedia.DesktopHost;

/// <summary>
/// Converts a Boolean binding value into WPF Visibility. Lets XAML show or hide elements according to ViewModel state.
/// </summary>
public sealed class BooleanToVisibilityConverter : IValueConverter
{
    public object Convert(object? value, Type targetType, object? parameter, CultureInfo culture)
    {
        return value is true ? Visibility.Visible : Visibility.Collapsed;
    }

    public object ConvertBack(object? value, Type targetType, object? parameter, CultureInfo culture)
    {
        return value is Visibility.Visible;
    }
}
